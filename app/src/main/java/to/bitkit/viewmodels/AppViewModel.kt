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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.app.NotificationManagerCompat
import androidx.core.net.toUri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.synonym.bitkitcore.Activity
import com.synonym.bitkitcore.ActivityFilter
import com.synonym.bitkitcore.FeeRates
import com.synonym.bitkitcore.LightningActivity
import com.synonym.bitkitcore.LightningInvoice
import com.synonym.bitkitcore.LnurlAuthData
import com.synonym.bitkitcore.LnurlChannelData
import com.synonym.bitkitcore.LnurlPayData
import com.synonym.bitkitcore.LnurlWithdrawData
import com.synonym.bitkitcore.OnChainInvoice
import com.synonym.bitkitcore.PaymentState
import com.synonym.bitkitcore.PaymentType
import com.synonym.bitkitcore.Scanner
import com.synonym.bitkitcore.SortDirection
import com.synonym.bitkitcore.UsdtQuote
import com.synonym.bitkitcore.UsdtTransferStatus
import com.synonym.paykit.Amount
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
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.asContextElement
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.filterNot
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.retryWhen
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.transformLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.lightningdevkit.ldknode.ChannelDataMigration
import org.lightningdevkit.ldknode.ClosureReason
import org.lightningdevkit.ldknode.Event
import org.lightningdevkit.ldknode.OutPoint
import org.lightningdevkit.ldknode.PaymentFailureReason
import org.lightningdevkit.ldknode.PaymentId
import org.lightningdevkit.ldknode.SpendableUtxo
import org.lightningdevkit.ldknode.SyncType
import org.lightningdevkit.ldknode.Txid
import to.bitkit.App
import to.bitkit.BuildConfig
import to.bitkit.R
import to.bitkit.data.CacheStore
import to.bitkit.data.SettingsStore
import to.bitkit.data.WalletConnectionRecovery
import to.bitkit.data.dto.AppUpdate
import to.bitkit.data.entities.TransferEntity
import to.bitkit.data.keychain.Keychain
import to.bitkit.data.keychain.RECOVERY_PIN_EXHAUSTED
import to.bitkit.data.requiresPaymentAuth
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
import to.bitkit.ext.getClipboardText
import to.bitkit.ext.getSatsPerVByteFor
import to.bitkit.ext.hasOneAmount
import to.bitkit.ext.isFixedAmount
import to.bitkit.ext.isHwUserCancellation
import to.bitkit.ext.isNodeUnavailable
import to.bitkit.ext.isSameAddress
import to.bitkit.ext.limitComment
import to.bitkit.ext.maxSendableSat
import to.bitkit.ext.maxWithdrawableSat
import to.bitkit.ext.minSendableSat
import to.bitkit.ext.minWithdrawableSat
import to.bitkit.ext.nowMillis
import to.bitkit.ext.nowMs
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
import to.bitkit.models.FeeRate
import to.bitkit.models.HwFundingSignedTx
import to.bitkit.models.HwWallet
import to.bitkit.models.HwWalletVendor
import to.bitkit.models.NewTransactionSheetDetails
import to.bitkit.models.NewTransactionSheetDirection
import to.bitkit.models.NewTransactionSheetType
import to.bitkit.models.NodeLifecycleState
import to.bitkit.models.PaykitAmount
import to.bitkit.models.PaykitAmountConversion
import to.bitkit.models.PaykitAmountError
import to.bitkit.models.PaykitAsset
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
import to.bitkit.models.msatCeilOf
import to.bitkit.models.msatFloorOf
import to.bitkit.models.safe
import to.bitkit.models.sanitizedDeeplinkLogValue
import to.bitkit.models.sanitizedQrLogValue
import to.bitkit.models.satsToMsat
import to.bitkit.models.toActivityFilter
import to.bitkit.models.toLdkNetwork
import to.bitkit.models.toTxType
import to.bitkit.nearby.isAddresslessWithoutInvoice
import to.bitkit.nearby.isBolt11Invoice
import to.bitkit.nfc.decoderInput
import to.bitkit.nfc.isRefusedScan
import to.bitkit.nfc.nfcPaymentRequest
import to.bitkit.repositories.ActivityRepo
import to.bitkit.repositories.BackupRepo
import to.bitkit.repositories.BlocktankRepo
import to.bitkit.repositories.ConnectivityRepo
import to.bitkit.repositories.ConnectivityState
import to.bitkit.repositories.CurrencyRepo
import to.bitkit.repositories.EarlierSend
import to.bitkit.repositories.HealthRepo
import to.bitkit.repositories.HwRetainedSend
import to.bitkit.repositories.HwRetainedSendRepo
import to.bitkit.repositories.HwWalletRepo
import to.bitkit.repositories.LightningRepo
import to.bitkit.repositories.LnurlPayInvoiceMismatchError
import to.bitkit.repositories.NodeEventUpdate
import to.bitkit.repositories.OnchainPreparedReceipt
import to.bitkit.repositories.OnchainSendAttempt
import to.bitkit.repositories.OnchainSendAttemptUnreadableError
import to.bitkit.repositories.OnchainSendBlockedError
import to.bitkit.repositories.OnchainSendNotDispatchedError
import to.bitkit.repositories.OnchainSendOutcome
import to.bitkit.repositories.OnchainSendPendingError
import to.bitkit.repositories.OnchainSendReviewEndedError
import to.bitkit.repositories.OnchainSendReviewInterruptedError
import to.bitkit.repositories.PaykitAppsRepo
import to.bitkit.repositories.PaykitPaymentRequestId
import to.bitkit.repositories.PaymentAbortedBeforeSend
import to.bitkit.repositories.PaymentPendingException
import to.bitkit.repositories.PendingPaymentNotification
import to.bitkit.repositories.PendingPaymentRepo
import to.bitkit.repositories.PendingPaymentResolution
import to.bitkit.repositories.PreActivityMetadataRepo
import to.bitkit.repositories.PubkyIdentityReadiness
import to.bitkit.repositories.PubkyRepo
import to.bitkit.repositories.PubkySignIn
import to.bitkit.repositories.QuickPayPaymentFailedError
import to.bitkit.repositories.QuickPayRepo
import to.bitkit.repositories.SamRockRepo
import to.bitkit.repositories.SparkExitRepo
import to.bitkit.repositories.TransferRepo
import to.bitkit.repositories.UsdtPreferencesRepo
import to.bitkit.repositories.UsdtRepo
import to.bitkit.repositories.WakeRepo
import to.bitkit.repositories.WalletRepo
import to.bitkit.repositories.WidgetsRepo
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
import to.bitkit.services.PubkyService
import to.bitkit.services.SparkError
import to.bitkit.services.paykit.PaykitAccountLoss
import to.bitkit.services.paykit.PaykitAllowance
import to.bitkit.services.paykit.PaykitAllowanceEvent
import to.bitkit.services.paykit.PaykitAllowanceNotice
import to.bitkit.services.paykit.PaykitAutomaticPayments
import to.bitkit.services.paykit.PaykitBitcoin
import to.bitkit.services.paykit.PaykitContactHold
import to.bitkit.services.paykit.PaykitContactPayment
import to.bitkit.services.paykit.PaykitDestination
import to.bitkit.services.paykit.PaykitFirstPayment
import to.bitkit.services.paykit.PaykitIncomingRequest
import to.bitkit.services.paykit.PaykitLivePaymentRails
import to.bitkit.services.paykit.PaykitMethodAttempt
import to.bitkit.services.paykit.PaykitOffer
import to.bitkit.services.paykit.PaykitOutcomeRank
import to.bitkit.services.paykit.PaykitPayAgain
import to.bitkit.services.paykit.PaykitPayResult
import to.bitkit.services.paykit.PaykitPayment
import to.bitkit.services.paykit.PaykitPaymentFailure
import to.bitkit.services.paykit.PaykitPaymentNews
import to.bitkit.services.paykit.PaykitPaymentPlan
import to.bitkit.services.paykit.PaykitPaymentScreen
import to.bitkit.services.paykit.PaykitRailNotSent
import to.bitkit.services.paykit.PaykitRequestNotifications
import to.bitkit.services.paykit.PaykitRequestsError
import to.bitkit.services.paykit.PaykitRingReturn
import to.bitkit.services.paykit.PaykitRingShopAnswer
import to.bitkit.services.paykit.PaykitRingShopEnding
import to.bitkit.services.paykit.PaykitSavingsFee
import to.bitkit.services.paykit.PaykitSavingsRetry
import to.bitkit.services.paykit.PaykitSignedTransaction
import to.bitkit.services.paykit.PaykitSpendingQuote
import to.bitkit.services.paykit.PaykitUsdtProfile
import to.bitkit.services.paykit.PaykitWalletAllowances
import to.bitkit.services.paykit.PaykitWalletRequests
import to.bitkit.services.paykit.PaykitWalletService
import to.bitkit.services.paykit.current
import to.bitkit.services.paykit.destinationsOf
import to.bitkit.services.paykit.failureMessage
import to.bitkit.services.paykit.payRequest
import to.bitkit.ui.MainActivity
import to.bitkit.ui.Routes
import to.bitkit.ui.components.AllowanceRoute
import to.bitkit.ui.components.Sheet
import to.bitkit.ui.components.SubscriptionRoute
import to.bitkit.ui.components.TimedSheetType
import to.bitkit.ui.screens.paymentrequests.PaykitNextToOpen
import to.bitkit.ui.screens.paymentrequests.PaymentRequestPresenter
import to.bitkit.ui.screens.paymentrequests.PaymentRequestWarning
import to.bitkit.ui.screens.paymentrequests.toPaykitAmount
import to.bitkit.ui.screens.wallets.send.HwRequestPayment
import to.bitkit.ui.screens.wallets.send.HwRetainedSendStatus
import to.bitkit.ui.screens.wallets.send.HwSendResult
import to.bitkit.ui.shared.toast.ToastEventBus
import to.bitkit.ui.shared.toast.ToastQueueManager
import to.bitkit.ui.sheets.SendRetryRoute
import to.bitkit.ui.sheets.SendRoute
import to.bitkit.ui.sheets.hardware.HardwareRoute
import to.bitkit.ui.theme.TRANSITION_SCREEN_MS
import to.bitkit.ui.utils.ALLOWANCE_LIMIT_TOAST
import to.bitkit.ui.utils.ALLOWANCE_OFFER_TOAST
import to.bitkit.ui.utils.ALLOWANCE_PAID_TOAST
import to.bitkit.ui.utils.PAUSED_TOAST
import to.bitkit.ui.utils.ScreenDeepLinks
import to.bitkit.ui.utils.UNCONFIRMED_TOAST
import to.bitkit.ui.utils.localizedPubkyAuthMessage
import to.bitkit.ui.utils.pausedToast
import to.bitkit.ui.utils.removeAccentTags
import to.bitkit.ui.utils.sendPaused
import to.bitkit.ui.utils.showToast
import to.bitkit.ui.utils.toastDescription
import to.bitkit.usecases.FormatMoneyValue
import to.bitkit.utils.AppError
import to.bitkit.utils.ClipboardPromptValidator
import to.bitkit.utils.Logger
import to.bitkit.utils.NetworkValidationHelper
import to.bitkit.utils.SignedTransactionId
import to.bitkit.utils.jsonLogOf
import to.bitkit.utils.timedsheets.TimedSheetManager
import to.bitkit.utils.timedsheets.sheets.AppUpdateTimedSheet
import to.bitkit.utils.timedsheets.sheets.BackupTimedSheet
import to.bitkit.utils.timedsheets.sheets.ContactRestartTimedSheet
import to.bitkit.utils.timedsheets.sheets.HighBalanceTimedSheet
import to.bitkit.utils.timedsheets.sheets.NfcTimedSheet
import to.bitkit.utils.timedsheets.sheets.NotificationsTimedSheet
import to.bitkit.utils.timedsheets.sheets.QuickPayTimedSheet
import to.bitkit.utils.timedsheets.sheets.UsdtTimedSheet
import to.bitkit.utils.timedsheets.sheets.WatchInstallTimedSheet
import to.bitkit.utils.timedsheets.sheets.WatchPairTimedSheet
import java.math.BigDecimal
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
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
    private val usdtRepo: UsdtRepo,
    private val samRockRepo: SamRockRepo,
    private val appUpdateSheet: AppUpdateTimedSheet,
    private val contactRestartSheet: ContactRestartTimedSheet,
    private val backupSheet: BackupTimedSheet,
    private val quickPaySheet: QuickPayTimedSheet,
    private val nfcSheet: NfcTimedSheet,
    private val notificationsSheet: NotificationsTimedSheet,
    private val usdtSheet: UsdtTimedSheet,
    private val usdtPreferences: UsdtPreferencesRepo,
    private val highBalanceSheet: HighBalanceTimedSheet,
    private val watchPairSheet: WatchPairTimedSheet,
    private val watchInstallSheet: WatchInstallTimedSheet,
    private val formatMoneyValue: FormatMoneyValue,
    private val widgetsRepo: WidgetsRepo,
    private val wakeRepo: WakeRepo,
    private val sparkExitRepo: SparkExitRepo,
    private val paymentRequestPresenter: PaymentRequestPresenter,
    private val paykitWalletService: PaykitWalletService,
    private val paykitRequests: PaykitWalletRequests,
    private val paykitRails: PaykitLivePaymentRails,
    private val paykitSavingsRetry: PaykitSavingsRetry,
    private val paykitAppsRepo: PaykitAppsRepo,
    private val walletAllowances: PaykitWalletAllowances,
    private val automaticPayments: PaykitAutomaticPayments,
    private val paykitNotifications: PaykitRequestNotifications,
    private val clock: Clock,
) : ViewModel() {
    val healthState = healthRepo.healthState

    val isOnline = connectivityRepo.isOnline
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), ConnectivityState.CONNECTED)

    private val _isSplashVisible = MutableStateFlow(true)
    val isSplashVisible = _isSplashVisible.asStateFlow()

    val forceCloseRemainingDuration = transferRepo.forceCloseRemainingDuration
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    private val _sendUiState = MutableStateFlow(SendUiState())
    val sendUiState = _sendUiState.asStateFlow()

    private val _quickPayData = MutableStateFlow<QuickPayRequest?>(null)
    val quickPayData = _quickPayData.asStateFlow()

    /** The Send sheet whose send has begun; see [beginSend]. */
    private var begunSendSheet: Sheet? = null

    private val scanMutex = Mutex()
    private val _contactScan = MutableStateFlow<ContactScan?>(null)
    internal val contactScan = _contactScan.asStateFlow()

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

    /** The transfers under way, null while they can't be read, which is tried again. */
    private val knownTransfers: Flow<List<TransferEntity>?>
        get() = transferRepo.activeTransfers
            .map<List<TransferEntity>, List<TransferEntity>?> { it }
            .retryWhen { error, attempt ->
                Logger.warn("Failed to read the transfers under way", error, context = TAG)
                emit(null)
                delay(TRANSFERS_RETRY_DELAY * (attempt + 1).toInt())
                true
            }

    /**
     * Whether nothing of the request under review waits for the node, as Spark alone pays it. It stays so once the node
     * runs, which the sheet can see a moment later.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    val isPaidBySparkAlone: StateFlow<Boolean> = _sendUiState
        .map { state -> state.requestInvoice?.let { it.bolt11 to state.amount } }
        .distinctUntilChanged()
        .flatMapLatest { payment ->
            val (bolt11, sats) = payment ?: return@flatMapLatest flowOf(false)
            lightningRepo.sparkAloneChanges.map {
                // The node is asked last, as Spark pays alone only until that runs.
                lightningRepo.canPayWithSparkAlone(sats, bolt11) ||
                    lightningRepo.lightningState.value.nodeLifecycleState.isRunning()
            }
        }
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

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
            if (_currentSheet.value is Sheet.Send) return@launch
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

    /**
     * Waits for the node's channels before a Lightning send. When Spark covers [amountSats] there is no wait for a
     * usable channel, also when the payment [needsNode]: a running node only publishes its current channels, which the
     * send limit reads, and a node not running yet is skipped, so a payment opened right after launch does not wait for
     * the node to start, but for what [awaitFirstNodeRun] waits for. When Spark comes to cover it only later, the wait
     * ends then in a wallet known to have no channel, unless the payment [needsNode], as one to a contact does. Without
     * [needsChannel], asked once no start is pending any more, the wait is only for the node.
     */
    private suspend fun waitForUsableChannels(
        walletGeneration: Long? = connectionRecovery.currentGeneration(),
        amountSats: ULong? = null,
        needsNode: Boolean = false,
        needsChannel: () -> Boolean = { true },
    ) {
        requireCurrentPaymentPreparation(walletGeneration)
        val isNodeRunning = lightningRepo.lightningState.value.nodeLifecycleState.isRunning()
        val sparkCovers = amountSats != null && lightningRepo.canSendWithSpark(amountSats)
        when {
            // A wait for a usable channel is shown, past a slow or queued start; with Spark covering, only the
            // channels are published
            !sparkCovers -> showingNodeWait {
                val sparkSats = amountSats.takeUnless { needsNode }
                waitUnless({ sparkSats?.let { awaitSparkAlonePays(it) } ?: awaitCancellation() }) {
                    lightningRepo.awaitPendingNodeStart()
                    if (needsChannel()) lightningRepo.waitForUsableChannels(awaitUsable = true)
                }
            }
            isNodeRunning -> lightningRepo.waitForUsableChannels(awaitUsable = false)
        }
        requireCurrentPaymentPreparation(walletGeneration)
        walletRepo.refreshMaxSendLightning()
        requireCurrentPaymentPreparation(walletGeneration)
    }

    /**
     * Waits for the node's first run since launch before an invoice for [sats] is paid, also when Spark covers it: a
     * channel nobody knows of yet may cover it too, and is used first then. A wallet known to have no channel doesn't
     * wait once Spark alone can pay. [hasAwaitedNodeId] is false where [isOwnInvoice] wasn't asked before.
     */
    private suspend fun awaitFirstNodeRun(sats: ULong, hasAwaitedNodeId: Boolean = true) {
        if (!lightningRepo.isBeforeFirstNodeRun(hasAwaitedNodeId) || lightningRepo.canPayWithSparkAlone(sats)) return
        showingNodeWait { waitUnless({ awaitSparkAlonePays(sats) }) { lightningRepo.awaitFirstNodeRun() } }
    }

    private suspend fun awaitSparkAlonePays(sats: ULong) {
        lightningRepo.sparkAloneChanges.first { lightningRepo.canPayWithSparkAlone(sats) }
    }

    /** Runs [wait], which ends early once [isNotNeeded] returns, and returns whether it did. */
    private suspend fun waitUnless(isNotNeeded: suspend () -> Unit, wait: suspend () -> Unit): Boolean =
        coroutineScope {
            val waiting = async { wait() }
            val ending = launch { isNotNeeded() }
            select {
                waiting.onAwait { false }
                ending.onJoin { true }
            }.also {
                waiting.cancel()
                ending.cancel()
            }
        }

    /** The events of Send in their order. */
    private val sendEvents = MutableSharedFlow<QueuedSendEvent>()
    private var amountContinuePending = false

    /**
     * Bumped when Amount is left or a contact's amount or balance changes, before the queue reaches that, so a Continue
     * still waiting can tell.
     */
    private var amountResets = 0L

    /** The session of the send whose balance is being switched. */
    @Volatile
    private var fundingSourceSwitch: Long? = null

    /** The switch that still loads something; see [waitForFundingSource]. */
    @Volatile
    private var fundingSourceWait: FundingSourceWait? = null

    /** The tap on the fee until its picker opened: once cancelled, by the next send event too, it opens none. */
    @Volatile
    private var speedAndFeeJob: Job? = null

    /** What a contact payment waits for before its review can be swiped; see [quoteContact]. */
    private var contactQuoteJob: Job? = null
    private var onchainSendRefreshJob: Job? = null

    /** The load of the fee rates, with the [sendSession] it is for; see [startFeeRatesLoad]. */
    @Volatile
    private var feeRatesLoad: Pair<Long, Job>? = null

    @Volatile
    private var sendStateGeneration = 0L
    private var paykitAmountConversion = PaykitAmountConversion()

    /** Bumped only when a new send starts, unlike [sendStateGeneration], which edits within one send also bump. */
    private val sendSessions = MutableStateFlow(0L)
    private val sendSession: Long get() = sendSessions.value

    /** The Paykit attempt and the transfer of the USDT payment this send made. */
    @Volatile
    private var usdtPayment: Pair<String, String>? = null

    /** The last transaction a hardware wallet paid a contact with, and that contact. */
    private var hardwareContactPayment: Pair<String, String>? = null

    private var maxRoutingFeeJob: Job? = null

    /** Whether the payer is approving the send; see [onSendApprovalChange]. */
    private val isSendApprovalPending = MutableStateFlow(false)

    /** Whether the Send sheet shows how its payment went; see [onPaymentResultShown]. */
    private val isPaymentResultShown = MutableStateFlow(false)

    /** What the last swipe approved, until it is paid; see [differsFromSwiped]. */
    private var swipedSend: SwipedSend? = null

    /** The way a contact was to be paid at the last swipe, with its [sendSession]: the only one the payer approved. */
    private var swipedContactWay: Pair<Long, PaykitReviewedWay>? = null

    /** Whether the last swipe hasn't passed its checks, or was cancelled at its warning or PIN: it confirms nothing. */
    private var isSwipeUnchecked = false

    /** The last [sendSession] whose on-chain payment started: a finished wallet sync no longer estimates it again. */
    private var confirmedSendSession: Long? = null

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
        contactQuoteJob?.cancel()
    }

    /**
     * Another amount or balance was picked, so a contact's quote and the Continue that waits end. So does a switch to
     * USDT, whose amount is another unit than the one being typed.
     */
    private fun onAmountOrBalancePicked() {
        if (activeContactPayment == null && contactQuoteJob == null) return
        onAmountLeft()
        if (fundingSourceWait?.source == SendFundingSource.Usdt) endFundingSourceWait()
    }

    private fun isNewAmount(amount: ULong): Boolean =
        _sendUiState.value.run { !paykitUsesUsdt && isAmountEditable && this.amount != amount }

    /**
     * Whether nothing may change the send anymore: a released swipe approved it as shown, or it is prepared, and saved
     * its tags with its attempt, before its fee is reviewed.
     */
    private fun isSendFrozen() = preparedFeeReview != null || isSendApprovalPending.value

    fun setSendEvent(event: SendEvent) {
        if (isSendFrozen() && event.changesReviewedSend()) return
        if (event is SendEvent.AddressContinue && event.isRecipientRead && recipientReadBlocked()) return
        when (event) {
            SendEvent.AmountContinue -> {
                if (amountContinuePending) return
                amountContinuePending = true
            }

            SendEvent.AmountReset -> onAmountLeft()
            is SendEvent.AmountChange -> if (isNewAmount(event.amount)) onAmountOrBalancePicked()
            is SendEvent.AmountMax -> if (isNewAmount(event.amount)) onAmountOrBalancePicked()

            // Read at the swipe itself, whose event waits for a balance that is still being switched.
            is SendEvent.SwipeToPay -> if (event.session == sendSession) keepSwipedContactWay()

            // Applied at once: behind an event that takes long, it could reach the next send.
            is SendEvent.CommentChange -> return onCommentChange(event)

            // The switch decides which fee there is to pick.
            SendEvent.SpeedAndFee -> if (fundingSourceSwitch == sendSession) return

            SendEvent.PaymentMethodSwitch, is SendEvent.PaymentMethodSelect -> {
                if (fundingSourceSwitch == sendSession) return
                fundingSourceSwitch = sendSession
                onAmountOrBalancePicked()
            }

            else -> Unit
        }
        val queued = QueuedSendEvent(event, sendSession, sendVisit, sendScreen)
        viewModelScope.launch { sendEvents.emit(queued) }
    }

    /** Whether [this] still counts at its turn, behind an event that took long. */
    private fun QueuedSendEvent.isCurrent() = when (event) {
        // A paste or read must not start a payment once Send was closed, or while it tells of an earlier one.
        SendEvent.Paste, is SendEvent.AddressContinue ->
            visit == sendVisit && _sendUiState.value.refusedByEarlierSend == null

        SendEvent.SpeedAndFee -> screen == sendScreen
        // An amount or a balance is only for the payment it was picked for.
        is SendEvent.AmountChange, is SendEvent.AmountMax, SendEvent.AmountContinue, SendEvent.PaymentMethodSwitch,
        is SendEvent.PaymentMethodSelect, is SendEvent.FundingSourceReady -> session == sendSession
        else -> true
    }

    private fun keepSwipedContactWay() {
        swipedContactWay = activeContactPayment?.let { sendSession to it.reviewedWay(_sendUiState.value) }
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

    val pubkyPublicKey = pubkyRepo.publicKey
    private var sheetTransitionJob: Job? = null

    // A sheet can update its contents in place. Only a new presentation supersedes a contact scan.
    @Volatile
    private var sheetVisit = 0L

    @Volatile
    private var receiptVisit = 0L

    // Set from the UI: a drawer or overlay sheet covers the screen.
    @Volatile
    private var isPaymentRequestOverlayVisible = false

    // Set from the UI: a profile deletion is prepared, asked about or under way there.
    @Volatile
    private var isProfileDeletionOpen = false

    /** The request or contact the Send sheet pays through Paykit, null for every other send. */
    @Volatile
    private var activeContactPayment: ContactPaymentContext? = null
    private var paymentRequestJob: Job? = null
    private val _openingContact = MutableStateFlow<String?>(null)

    /** The contact whose payment details are read before Send opens on its payment. */
    val openingContact = _openingContact.asStateFlow()

    private val _payAgainPrompt = MutableStateFlow<PayAgainPrompt?>(null)

    /** Asks whether to pay a contact while an earlier payment to it can still go through. */
    val payAgainPrompt = _payAgainPrompt.asStateFlow()

    /** What the user was asked for the contact that Send pays, or is about to open for, for as long as it does. */
    private val payAgain = MutableStateFlow<PaykitPayAgain?>(null)

    /** Whether the review of [activeContactPayment] is on screen, not its Amount step. */
    private var isContactPaymentReviewed = false

    /** Whether [activeContactPayment] was handed to Paykit: its end is shown and its review never closes by itself. */
    @Volatile
    private var isContactPaymentUnderWay = false

    /** The Paykit attempt that pays [activeContactPayment], with the [sendSession] that made it. */
    @Volatile
    private var contactAttempt: Pair<Long, String>? = null

    /** The payment whose success Send opened since it began to pay [activeContactPayment]. */
    private var openedSuccess: String? = null

    // The key of the request whose review last said that it expired.
    private var keyToldExpired: String? = null

    // Sheets still sliding out after they closed, timed by the coroutine clock: no payment request opens into one.
    private val sheetsSlidingOut = AtomicInteger(0)
    private var isUsdtIntroPresented = false
    private var transitionSheet: Sheet? = null

    private var queuedPairingCodeRequestId: Long? = null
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
            is Event.PaymentReceived ->
                update.settledReceiveInvoice?.bolt11 in bolt11s || event.paymentHash in paymentHashes

            is Event.OnchainTransactionReceived ->
                update.settledReceiveAddress?.address in onchainAddresses ||
                    event.details.outputs.any { it.scriptpubkeyAddress in onchainAddresses }

            else -> false
        }
    }

    private val processedPaymentsLock = Any()
    private val processedPayments = mutableSetOf<String>()

    /** By payment hash, whether the event of a Lightning payment said that it failed since Send last sent it. */
    private val failedByEvent = ConcurrentHashMap<String, Boolean>()

    /** By payment hash, which a retry shares, the last attempt of Send to pay a Lightning invoice. */
    private val lightningAttempts = ConcurrentHashMap<String, LightningAttempt>()

    /** By payment hash, the failure of a pending payment that the node couldn't confirm. It can be an earlier one's. */
    private val unconfirmedFailures = ConcurrentHashMap<String, Event.PaymentFailed>()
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

    // The payment going out, which holds back the next one until it ends or its send is dismissed.
    private val paymentSubmission = AtomicReference<PaymentSubmission?>()

    // The prepared send whose mining fee is above the reviewed one, held until it is approved again or cancelled.
    @Volatile
    private var preparedFeeReview: PreparedFeeReview? = null

    @Volatile
    private var isSendReviewVisible = true
    private val activePaymentSubmissions = mutableSetOf<Any>()
    private val timedSheetManager = timedSheetManagerProvider(viewModelScope).apply {
        registerSheet(appUpdateSheet)
        // Registered before USDT at the same priority, as what the user already set up comes first.
        registerSheet(contactRestartSheet)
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
    private var isCompletingMigration = false
    private var isCompletingRestoreHold = false

    /** The height each on-chain sync pass reported since the node started: the extra wallets sync apart. */
    private val onchainSyncedSinceStart = mutableMapOf<SyncType, UInt>()
    private var addressValidationJob: Job? = null

    /**
     * A request read or entered during this Send visit: a camera, gallery, paste or nearby read on the recipient
     * screen, an address continued, or a read from Send's own scanner. It is cancelled when Send closes or the user
     * enters a request manually.
     */
    private var sendVisitScanJob: Job? = null

    /** Counts the visits of Send, which end when it is closed or opened anew, not when a scan resets its payment. */
    @Volatile
    private var sendVisit = 0L

    /** Bumped when Send shows another screen, so the fee picker asked for on the one before never opens over it. */
    private var sendScreen = 0L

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
    fun setShowForgotPin(value: Boolean) {
        _showForgotPinSheet.value = value
    }

    fun setIsAuthenticated(value: Boolean) {
        if (value && wipeState.value.isGateUp) return
        // Counted first, so whoever the lock resumes sees it.
        if (!value) lockGeneration++
        _isAuthenticated.value = value
        if (!value) return

        markDeferredScanUnlocked()

        val sheet = _currentSheet.value
        if (sheet != null && hasDeferredScan() && canCloseSheetForDeferredScan(sheet)) {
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
        if (isSendFrozen()) return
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
        if (isSendFrozen()) return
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

    init {
        viewModelScope.launch {
            // Cleared again on Starting: a sync from a stopping node can land after the stop cleared it.
            lightningRepo.lightningState.map { it.nodeLifecycleState }.distinctUntilChanged().collect {
                if (!it.isRunning()) onchainSyncedSinceStart.clear()
            }
        }
        viewModelScope.launch {
            // The fee estimated before the wallet's first sync is a placeholder, since it had no coins yet. One from
            // the coins of an earlier run can be out of date once this run has synced.
            lightningRepo.lightningState.map { it.hasSavingsHistory to it.hasSyncedSavings }
                .distinctUntilChanged()
                .filter { (hasSavingsHistory, _) -> hasSavingsHistory }
                .collectLatest { refreshSendAfterSavingsSync() }
        }
        viewModelScope.launch {
            usdtPreferences.enabled.distinctUntilChanged().collect {
                updateCanSwitchWallet()
            }
        }
        viewModelScope.launch {
            ToastEventBus.events.filterNot { it.waitsForUnlock }.collect {
                toast(it)
            }
        }
        viewModelScope.launch { isAuthenticated.collect { toastManager.setLocked(!it) } }
        viewModelScope.launch {
            // They would tell the next identity.
            paykitAppsRepo.signInEnds.collect {
                toastManager.dismissTagged(
                    UNCONFIRMED_TOAST,
                    ALLOWANCE_PAID_TOAST,
                    ALLOWANCE_LIMIT_TOAST,
                    ALLOWANCE_OFFER_TOAST,
                )
            }
        }
        viewModelScope.launch {
            // One told before the lock doesn't come again after it. A sign-out can still wait for a last backup.
            merge(
                isAuthenticated.drop(1).filterNot { it },
                paykitWalletService.signedIn.filter { it == null },
            ).collect {
                toastManager.dismissTagged(ALLOWANCE_PAID_TOAST, ALLOWANCE_LIMIT_TOAST, ALLOWANCE_OFFER_TOAST)
            }
        }
        observeEarlierContactPayments()
        viewModelScope.launch {
            // Only the latest one is kept until the unlock.
            ToastEventBus.events.filter { it.waitsForUnlock }.collectLatest {
                isAuthenticated.first { isUnlocked -> isUnlocked }
                toast(it)
            }
        }
        viewModelScope.launch {
            paykitAppsRepo.untoldOutcomes.collect { it.showToast(context) }
        }
        viewModelScope.launch { pubkyRepo.resumeRingShop()?.let { showRingShopAnswer(it) } }
        viewModelScope.launch {
            // Delays are required for auth check on launch functionality
            delay(AUTH_CHECK_INITIAL_DELAY_MS)
            resetIsAuthenticatedState()
            delay(AUTH_CHECK_SPLASH_DELAY_MS)
            _isSplashVisible.update { false }
        }
        viewModelScope.launch {
            var wasGateUp = false
            wipeState.collect {
                // The sign-in, whose end clears this too, stays the same for a wipe with nobody signed in.
                keyToldExpired = null
                if (it == WipeState.Running || it is WipeState.Failed) hideNewTransactionSheet()
                when {
                    it.isGateUp -> setIsAuthenticated(false)
                    // A gate that drops without a wipe, e.g. once an unreadable intent reads as none, leaves the
                    // launch auth state stale
                    wasGateUp -> resetIsAuthenticatedStateInternal()
                }
                // An open payment or request is the wiped wallet's
                if (it == WipeState.Running || it is WipeState.Failed) hideSheet(shouldFlushDeferredScan = false)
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
                // A contact's payment still opening must not open, or say why it can't, behind the lock.
                if (authenticated) {
                    timedSheetManager.reevaluate()
                } else {
                    _contactScan.value?.cancel()
                    cancelContactPaymentOpening()
                }
            }
        }
        observePaymentRequests()
        observeAllowances()
        viewModelScope.launch {
            // A watch with Bitkit that connects while Home shows gets its prompt then, not on the next Home visit.
            watchPairSheet.watchChanges().collect { timedSheetManager.reevaluate() }
        }
        viewModelScope.launch {
            contactRestartSheet.loss.collect {
                if (it == PaykitAccountLoss.State.None) hideContactRestart() else timedSheetManager.reevaluate()
            }
        }
        viewModelScope.launch {
            // Its sheet can appear just after the loss is gone.
            currentSheet.collect {
                if (contactRestartSheet.loss.value == PaykitAccountLoss.State.None) hideContactRestart()
            }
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
            pubkyRepo.adoptedSourceLost.collect { lost ->
                if (lost) {
                    ToastEventBus.send(
                        type = Toast.ToastType.ERROR,
                        title = context.getString(R.string.profile__source_lost),
                    )
                    // A payment or request that is open or still opening is the lost identity's, and would cover the
                    // screen this goes to
                    cancelContactPaymentOpening()
                    // A scan that waits would cover it as well, also once the app is unlocked. The user can open its
                    // link again
                    dropDeferredScans()
                    hideSheet()
                    mainScreenEffect(MainScreenEffect.NavigateToPubkyChoice)
                    pubkyRepo.clearAdoptedSourceLost()
                }
            }
        }
        viewModelScope.launch {
            pubkyRepo.contactImportFailure.collect { error ->
                if (error != null) {
                    if (!ToastEventBus.sendPaused(error, context)) {
                        ToastEventBus.send(
                            type = Toast.ToastType.ERROR,
                            title = context.getString(R.string.common__error),
                            description = error.toastDescription(context),
                        )
                    }
                    pubkyRepo.clearContactImportFailure()
                }
            }
        }
        observeReceiveSheetInvoice()
        observeReceiveSheetClosed()
        observePayScreen()
        observeOpenRequest()
        observeLdkNodeEvents()
        observeLightningUsableChannels()
        observePaymentsEndedByPaykit()
        observePubkySessionConnectivity()
        observeSendEvents()
        viewModelScope.launch {
            checkCriticalAppUpdate()
        }
        viewModelScope.launch {
            migrationService.isShowingMigrationLoading.collect { isShowing ->
                if (isShowing) {
                    @Suppress("SwallowedException")
                    try {
                        withTimeout(MIGRATION_LOADING_TIMEOUT_MS) {
                            migrationService.isShowingMigrationLoading.first { !it }
                        }
                    } catch (e: TimeoutCancellationException) {
                        val timeoutSecs = MIGRATION_LOADING_TIMEOUT_MS / 1000
                        Logger.warn("Migration loading timeout (${timeoutSecs}s), dismissing", context = TAG)
                        migrationService.setShowingMigrationLoading(false)
                    }
                } else {
                    if (migrationService.needsPostMigrationSync()) {
                        ToastEventBus.send(
                            type = Toast.ToastType.WARNING,
                            title = context.getString(R.string.migration__network_required_title),
                            description = context.getString(R.string.migration__network_required_msg),
                        )
                    }
                }
            }
        }
    }

    /** A channel can become usable long after it is ready, as with a slow peer or a reconnect. */
    private fun observeLightningUsableChannels() {
        viewModelScope.launch {
            lightningRepo.lightningState
                .map { state -> state.channels.any { it.isUsable } }
                .distinctUntilChanged()
                .filter { it }
                // A child per read: one that a wallet change cancels leaves the collection running.
                .collect { coroutineScope { launch { settleTransfersAndReadBalances() } } }
        }
    }

    private fun observeLdkNodeEvents() {
        viewModelScope.launch {
            lightningRepo.nodeEventUpdates.collect { handleLdkEvent(it) }
        }
        viewModelScope.launch {
            // The node can say more of a payment once it synced, and Spark once it is connected.
            merge(
                lightningRepo.nodeEvents.filterIsInstance<Event.SyncCompleted>(),
                lightningRepo.isSparkReady.filter { it },
            ).conflate().collect {
                quickPayRepo.reconcileAgainstLdk()
                endFailedPendingSends()
            }
        }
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

    private fun observePayScreen() {
        viewModelScope.launch {
            try {
                // The PIN lock and a reset cover the sheet and leave it set.
                combine(_currentSheet, _isAuthenticated, isPaymentResultShown) { sheet, isUnlocked, isEnded ->
                    sheet is Sheet.Send && isUnlocked && !isEnded
                }
                    .distinctUntilChanged()
                    .collect { backupRepo.setPayScreenOpen(it) }
            } finally {
                backupRepo.setPayScreenOpen(false)
            }
        }
    }

    private fun observeOpenRequest() {
        viewModelScope.launch {
            try {
                _currentSheet.map { (it as? Sheet.Send)?.request?.key }
                    .distinctUntilChanged()
                    .collect { automaticPayments.setOpenRequest(it) }
            } finally {
                automaticPayments.setOpenRequest(null)
            }
        }
    }

    fun checkAdoptedPubkySource() {
        viewModelScope.launch { pubkyRepo.checkAdoptedSource() }
    }

    private val _isSparkExitRequested = MutableStateFlow(false)
    private val isInBackground = MutableStateFlow(false)

    /** An emergency exit notification was tapped; kept until the UI opens the exit, so a cold start keeps it. */
    val isSparkExitRequested = _isSparkExitRequested.asStateFlow()

    fun onSparkExitNotificationTapped() = _isSparkExitRequested.update { true }

    /**
     * The notification of a payment request, a subscription reminder or an offer was tapped: what [key] names opens
     * before any other, once the unlocked wallet lists it.
     */
    fun onPaykitNotificationTapped(key: String) {
        // It would open again once the user closed it.
        if (isReviewing(key)) return
        paymentRequestPresenter.open(key)
        presentIncomingPaymentRequest()
    }

    /** Whether the sheet on screen is the review of the payment or offer [key] names. */
    private fun isReviewing(key: String): Boolean {
        val reviewed = when (val sheet = currentSheet.value) {
            is Sheet.Send -> sheet.request?.key
            is Sheet.Subscription -> (sheet.route as? SubscriptionRoute.Review)
                ?.let { PaykitOffer.key(PaykitOffer.Kind.SUBSCRIPTION, it.id) }

            is Sheet.Allowance -> (sheet.route as? AllowanceRoute.Review)
                ?.let { PaykitOffer.key(PaykitOffer.Kind.ALLOWANCE, it.entryId) }

            else -> null
        }
        return reviewed == key
    }

    /** A Spark emergency exit is under way, so the Savings transfer banner on Home opens its progress. */
    val isSparkExiting: StateFlow<Boolean> = sparkExitRepo.state.map { it.isExiting }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)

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
    fun startWakePresence() {
        isInBackground.update { false }
        wakeRepo.onAppForeground()
    }

    fun stopWakePresence() {
        isInBackground.update { true }
        wakeRepo.onAppBackground()
    }

    fun onSheetVisible(sheet: Sheet?) {
        // Marked only once its sheet is visible, opened by itself or from the list, so it never opens by itself again.
        // The subscription's own review covers its first payment until that has its review.
        val send = (sheet as? Sheet.Send)?.takeUnless { it.isFirstPayment && it.isPreparing }
        if (send?.request != null && send === currentSheet.value && _isAuthenticated.value) {
            val request = send.request
            val session = paykitNotifications.generation
            viewModelScope.launch(bgDispatcher) {
                paymentRequestPresenter.markShown(request)
                if (!send.isPreparing) paykitNotifications.dismissShownRequest(request, session)
            }
        }
        if (sheet is Sheet.Subscription && sheet === currentSheet.value && _isAuthenticated.value) {
            val route = sheet.route as? SubscriptionRoute.Review ?: return
            viewModelScope.launch(bgDispatcher) { paymentRequestPresenter.markSubscriptionShown(route.id) }
            return
        }
        if (sheet is Sheet.Allowance && sheet === currentSheet.value && _isAuthenticated.value) {
            val route = sheet.route as? AllowanceRoute.Review ?: return
            viewModelScope.launch(bgDispatcher) { paymentRequestPresenter.markAllowanceShown(route.entryId) }
            return
        }
        if (sheet is Sheet.TimedSheet && sheet.type == TimedSheetType.USDT) {
            if (sheet === currentSheet.value && _isAuthenticated.value) {
                viewModelScope.launch { settingsStore.update { it.copy(hasSeenUsdtIntro = true) } }
            }
            return
        }
    }

    private fun handleLdkEvent(update: NodeEventUpdate) {
        val event = update.event
        if (!walletRepo.walletExists()) return
        val walletGeneration = connectionRecovery.currentGeneration()
        Logger.debug("LDK-node event received in $TAG: ${jsonLogOf(event)}", context = TAG)

        val receiveSheetToClose = receiveSheetContext?.takeIf { context ->
            context.isSettledBy(update) && _currentSheet.value === context.sheet
        }

        viewModelScope.launch {
            runCatching {
                when (event) {
                    is Event.BalanceChanged -> handleBalanceChanged()
                    is Event.ChannelClosed -> handleChannelClosed(event)
                    is Event.ChannelPending -> handleChannelPending()
                    is Event.ChannelReady -> handleChannelReady()
                    is Event.OnchainTransactionConfirmed -> handleOnchainTransactionConfirmed(event)
                    is Event.OnchainTransactionEvicted -> handleOnchainTransactionEvicted(event)
                    is Event.OnchainTransactionReceived -> handleOnchainTransactionReceived(event, receiveSheetToClose)
                    is Event.OnchainTransactionReorged -> handleOnchainTransactionReorged(event)
                    is Event.OnchainTransactionReplaced -> handleOnchainTransactionReplaced(event)
                    is Event.PaymentClaimable -> Unit
                    is Event.PaymentFailed -> handlePaymentFailed(event, update.isOfSpark)
                    is Event.PaymentForwarded -> Unit
                    is Event.PaymentReceived -> handlePaymentReceived(event, receiveSheetToClose, walletGeneration)
                    is Event.PaymentSuccessful -> handlePaymentSuccessful(event)
                    is Event.ProbeFailed -> Unit
                    is Event.ProbeSuccessful -> Unit
                    is Event.SpliceFailed -> Unit
                    is Event.SplicePending -> Unit
                    is Event.SyncCompleted -> handleSyncCompleted(event)
                    is Event.SyncProgress -> Unit
                }
            }.onFailure { e ->
                if (e is CancellationException) throw e
                Logger.error("LDK event handler error", e, context = TAG)
            }
        }
    }

    private suspend fun handleBalanceChanged() {
        walletRepo.syncBalances()
        transferRepo.syncTransferStates()
    }

    private suspend fun handleChannelReady() {
        settleTransfersAndReadBalances()
        notifyChannelReady()
        delay(CHANNEL_USABILITY_REFRESH_DELAY_MS)
        settleTransfersAndReadBalances()
    }

    private suspend fun settleTransfersAndReadBalances() {
        transferRepo.syncTransferStates()
        walletRepo.syncBalances()
    }

    private suspend fun handleChannelPending() = transferRepo.syncTransferStates()

    private suspend fun handleChannelClosed(event: Event.ChannelClosed) {
        val reason = event.reason
        if (reason != null) {
            val (isCounterpartyClose, isForceClose) = classifyClosureReason(reason)
            if (isCounterpartyClose) {
                createTransferForCounterpartyClose(event.channelId, isForceClose)
                showSheet(Sheet.ConnectionClosed)
            }
        }
        transferRepo.syncTransferStates()
        walletRepo.syncBalances()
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

    private suspend fun handleSyncCompleted(event: Event.SyncCompleted) {
        // Recorded before suspending, so a node restart that follows clears it.
        recordOnchainSync(event)
        val settings = settingsStore.data.first()
        val isNeeded = settings.pendingRestoreAddressTypePrune || settings.pendingRestoreActivitySeen ||
            migrationService.isShowingMigrationLoading.value || migrationService.isRestoringFromRNRemoteBackup.value ||
            migrationService.needsPostMigrationSync()
        val allWalletsSyncedHeight = if (isNeeded && isOnchainSync(event)) allOnchainWalletsSyncedHeight() else null
        allWalletsSyncedHeight?.let { completePendingRestoreActivitySeen(it) }

        // Read after the suspensions above, which another sync's handler may have spent finishing this work.
        val pendingPrune = settingsStore.data.first().pendingRestoreAddressTypePrune
        val isShowingLoading = migrationService.isShowingMigrationLoading.value
        val isRestoringRemote = migrationService.isRestoringFromRNRemoteBackup.value
        val needsPostMigrationSync = migrationService.needsPostMigrationSync()
        val isMigrating = isShowingLoading || needsPostMigrationSync || isRestoringRemote

        when {
            isMigrating && allWalletsSyncedHeight == null -> Unit
            (isShowingLoading || needsPostMigrationSync) && !isCompletingMigration -> completeMigration()
            isRestoringRemote && !isCompletingMigration -> completeRNRemoteBackupRestore()
            pendingPrune && allWalletsSyncedHeight != null -> {
                settingsStore.update { it.copy(pendingRestoreAddressTypePrune = false) }
                delay(POST_RESTORE_PRUNE_DELAY_MS)
                walletRepo.pruneEmptyAddressTypesAfterRestore()
                walletRepo.debounceSyncByEvent()
            }

            !isShowingLoading && !needsPostMigrationSync && !isCompletingMigration -> {
                retryPendingMigrationData()
                walletRepo.debounceSyncByEvent()
            }
            else -> Unit
        }
    }

    private fun isOnchainSync(event: Event.SyncCompleted) =
        event.syncType == SyncType.ONCHAIN_WALLET || event.syncType == SyncType.ADDITIONAL_ONCHAIN_WALLETS

    private fun recordOnchainSync(event: Event.SyncCompleted) {
        if (isOnchainSync(event)) onchainSyncedSinceStart[event.syncType] = event.syncedBlockHeight
    }

    private suspend fun allOnchainWalletsSyncedHeight(): UInt? {
        if (onchainSyncedSinceStart[SyncType.ONCHAIN_WALLET] == null) return null
        // Unknown wallets wait for the next sync rather than count as none.
        val hasAdditionalWallets = lightningRepo.hasAdditionalWallets().getOrNull() ?: return null
        // Read after the suspension: a node restart meanwhile clears the heights.
        val primary = onchainSyncedSinceStart[SyncType.ONCHAIN_WALLET] ?: return null
        if (!hasAdditionalWallets) {
            // Drop a height left by extra wallets since removed, so adding one back waits for its sync.
            onchainSyncedSinceStart.remove(SyncType.ADDITIONAL_ONCHAIN_WALLETS)
            return primary
        }
        val additional = onchainSyncedSinceStart[SyncType.ADDITIONAL_ONCHAIN_WALLETS] ?: return null
        return minOf(primary, additional)
    }

    private suspend fun retryPendingMigrationData() {
        isCompletingMigration = true
        try {
            if (!migrationService.shouldRetryPendingMigrationData()) return
            migrationService.reapplyMetadataAfterSync()
            if (migrationService.canCleanupAfterMigration) migrationService.cleanupAfterMigration()
        } finally {
            isCompletingMigration = false
        }
    }

    private suspend fun completePendingRestoreActivitySeen(syncedBlockHeight: UInt) {
        // Claimed before the first suspension, so a later sync completing while this sweep runs cannot record its
        // higher tip and silence a new receive confirmed in between.
        if (isCompletingRestoreHold) return
        isCompletingRestoreHold = true
        try {
            val restoreStartedAt = settingsStore.data.first().pendingRestoreActivitySeenSince
            if (restoreStartedAt <= 0) return
            Logger.info("Marking activities replayed by the first sync after restore as seen", context = TAG)
            // Bounded by the restore start so a payment arriving mid-restore keeps its unseen state.
            activityRepo.markAllUnseenActivitiesAsSeen(startedBefore = restoreStartedAt.toULong()).onSuccess {
                settingsStore.update { settings ->
                    if (!settings.pendingRestoreActivitySeen) return@update settings
                    settings.copy(
                        pendingRestoreActivitySeenSince = 0,
                        restoreSyncedBlockHeight = syncedBlockHeight.toLong(),
                    )
                }
            }
        } finally {
            isCompletingRestoreHold = false
        }
    }

    private suspend fun completeRNRemoteBackupRestore() {
        isCompletingMigration = true
        try {
            if (!applyPendingChannelMigration()) {
                finishMigrationWithError()
                return
            }

            activityRepo.syncLdkNodePayments()
            migrationService.reapplyMetadataAfterSync()
            activityRepo.syncActivities()
            walletRepo.syncBalances()

            migrationService.setNeedsPostMigrationSync(false)
            migrationService.setRestoringFromRNRemoteBackup(false)
            if (migrationService.canCleanupAfterMigration) {
                migrationService.cleanupAfterMigration()
                migrationService.setShowingMigrationLoading(false)
            } else {
                Logger.info("Post-migration sync incomplete (remote restore), will retry on next sync", context = TAG)
                migrationService.setShowingMigrationLoading(false)
            }
        } finally {
            isCompletingMigration = false
        }
    }

    /** Whether channels from the RN app wait for a node start to take them, so a wipe keeps their only copy. */
    suspend fun isChannelMigrationPending(): Boolean = withContext(bgDispatcher) {
        migrationService.shouldWarnAboutChannelsOnReset()
    }

    private fun buildChannelMigrationIfAvailable(): ChannelDataMigration? {
        val migration = migrationService.peekPendingChannelMigration() ?: return null
        return ChannelDataMigration(
            channelManager = migration.channelManager.map { it.toUByte() },
            channelMonitors = migration.channelMonitors.map { monitor -> monitor.map { it.toUByte() } },
        )
    }

    private suspend fun applyPendingChannelMigration(): Boolean {
        migrationService.lockChannelMigration()
        try {
            val channelMigration = buildChannelMigrationIfAvailable() ?: return true
            lightningRepo.stop().onFailure {
                Logger.error("Failed to stop node during remote restore restart", it, context = TAG)
            }
            if (lightningRepo.lightningState.value.nodeLifecycleState.isRunningOrStarting()) {
                Logger.error("Node still running, pending channel migration was not applied", context = TAG)
                return false
            }
            delay(REMOTE_RESTORE_NODE_RESTART_DELAY_MS)
            var applied = false
            lightningRepo.start(channelMigration = channelMigration, shouldRetry = false)
                .onSuccess {
                    migrationService.consumePendingChannelMigration()
                    walletRepo.syncNodeAndWallet()
                    walletRepo.syncBalances()
                    applied = true
                }
                .onFailure { e ->
                    Logger.error("Failed to restart node after remote restore", e, context = TAG)
                }
            return applied
        } finally {
            migrationService.unlockChannelMigration()
        }
    }

    private suspend fun completeMigration() {
        if (isCompletingMigration) return
        isCompletingMigration = true

        runCatching {
            activityRepo.syncLdkNodePayments().onFailure { e ->
                Logger.warn("Failed to get payments during migration: $e", e, context = TAG)
            }
            activityRepo.markAllUnseenActivitiesAsSeen()

            if (!applyPendingChannelMigration()) {
                finishMigrationWithError()
                return@runCatching
            }

            walletRepo.syncNodeAndWallet()
                .onSuccess { finishMigrationSuccessfully() }
                .onFailure { e ->
                    Logger.warn("Sync failed during migration: $e", e, context = TAG)
                    finishMigrationWithFallbackSync()
                }
        }.onFailure { e ->
            Logger.error("Migration completion error: $e", e, context = TAG)
            finishMigrationWithError()
        }.also {
            isCompletingMigration = false
        }
    }

    private suspend fun finishMigrationSuccessfully() {
        activityRepo.syncLdkNodePayments()
        transferRepo.syncTransferStates()
        migrationService.reapplyMetadataAfterSync()

        migrationService.setNeedsPostMigrationSync(false)
        migrationService.setRestoringFromRNRemoteBackup(false)
        if (migrationService.canCleanupAfterMigration) {
            migrationService.cleanupAfterMigration()
            migrationService.setShowingMigrationLoading(false)
            delay(MIGRATION_AUTH_RESET_DELAY_MS)
            resetIsAuthenticatedStateInternal()
        } else {
            Logger.info("Post-migration sync incomplete, will retry on next sync", context = TAG)
            migrationService.setShowingMigrationLoading(false)
        }
    }

    private suspend fun finishMigrationWithFallbackSync() {
        walletRepo.syncBalances()
        activityRepo.syncLdkNodePayments()
        transferRepo.syncTransferStates()
        migrationService.reapplyMetadataAfterSync()

        migrationService.setNeedsPostMigrationSync(false)
        migrationService.setRestoringFromRNRemoteBackup(false)
        if (migrationService.canCleanupAfterMigration) {
            migrationService.cleanupAfterMigration()
            migrationService.setShowingMigrationLoading(false)
            delay(MIGRATION_AUTH_RESET_DELAY_MS)
            resetIsAuthenticatedStateInternal()
        } else {
            Logger.info("Post-migration sync incomplete (fallback), will retry on next sync", context = TAG)
            migrationService.setShowingMigrationLoading(false)
        }
    }

    private suspend fun finishMigrationWithError() {
        migrationService.setShowingMigrationLoading(false)
        delay(MIGRATION_AUTH_RESET_DELAY_MS)
        resetIsAuthenticatedStateInternal()
        toast(
            type = Toast.ToastType.ERROR,
            title = "Migration Warning",
            description = "Migration completed but node restart failed. Please restart the app."
        )
    }

    private suspend fun handleOnchainTransactionConfirmed(event: Event.OnchainTransactionConfirmed) {
        activityRepo.handleOnchainTransactionConfirmed(event.txid, event.details)
        notifyPaymentReceived(event)
    }

    private suspend fun handleOnchainTransactionEvicted(event: Event.OnchainTransactionEvicted) {
        activityRepo.handleOnchainTransactionEvicted(event.txid)
        // A balance derived before the receipt left the mempool would keep a replaced close out of In Transfer.
        walletRepo.syncBalances()
        notifyTransactionRemoved(event)
    }

    private suspend fun handleOnchainTransactionReceived(
        event: Event.OnchainTransactionReceived,
        receiveSheetToClose: ReceiveSheetContext?,
    ) {
        closeSettledReceiveSheet(receiveSheetToClose)
        notifyPaymentReceived(event)
    }

    private suspend fun handleOnchainTransactionReorged(event: Event.OnchainTransactionReorged) {
        activityRepo.handleOnchainTransactionReorged(event.txid)
        notifyTransactionUnconfirmed()
    }

    private suspend fun handleOnchainTransactionReplaced(event: Event.OnchainTransactionReplaced) {
        // If the replaced transaction was just boosted via RBF from within the app, we already show a
        // dedicated boost success toast; suppress the generic "transaction replaced" toast to avoid
        // flakiness/noise (notably in E2E flows).
        val shouldSuppressReplacedToast = activityRepo
            .getOnchainActivityByTxId(event.txid)
            ?.let { it.isBoosted && it.txType == PaymentType.SENT } == true

        activityRepo.handleOnchainTransactionReplaced(event.txid, event.conflicts)
        walletRepo.syncBalances()
        if (!shouldSuppressReplacedToast) {
            notifyTransactionReplaced(event)
        }
    }

    private suspend fun handlePaymentFailed(event: Event.PaymentFailed, isOfSpark: Boolean) {
        // Taken before anything waits: Send can stop waiting for its attempt meanwhile, or make another of the hash.
        val eventHash = event.paymentHash ?: event.paymentId
        val isOfSend = eventHash != null && failedByEvent.put(eventHash, true) == false
        val attempt = eventHash?.let { lightningAttempts[it] }
        val isAwaited = attempt?.isAwaited == true
        val update = NodeEventUpdate(event, isOfSpark = isOfSpark)
        if (isAwaited) attempt.failureUpdate.value = update
        // The retry can have gone out since the failure was told. It ends nothing then, a QuickPay neither, and isn't
        // kept, so that the retry's own failure is told once.
        if (lightningRepo.isOfEarlierAttempt(event, isOfSpark)) {
            if (isOfSend) failedByEvent.replace(eventHash, true, false)
            attempt?.failureUpdate?.compareAndSet(update, null)
            return
        }
        val outcome = quickPayRepo.signalCompletion(
            paymentId = event.paymentId,
            paymentHash = event.paymentHash,
            success = false,
            failureReason = event.reason,
        )
        val paymentHash = event.paymentHash ?: outcome.invoicePaymentHash ?: event.paymentId
        if (paymentHash != null) {
            refreshPaymentActivity(paymentHash)
            // It can be an earlier attempt's, so Send itself tells the end of one it waited for then or made since.
            if (isAwaited || outcome.isHeld) return
            val isUnconfirmed = outcome.isOfEarlierPayment || lightningRepo.canStillPay(paymentHash, isOfSpark)
            // Asked again and last, as QuickPay can send the retry while the activity is refreshed.
            if (lightningRepo.isOfEarlierAttempt(event, isOfSpark)) return
            if (eventHash?.let { lightningAttempts[it] } !== attempt) return
            val isPending = pendingPaymentRepo.isPending(paymentHash)
            if (isUnconfirmed && (isPending || attempt != null)) {
                // What may still go through stays pending, and how Send ended otherwise was told.
                if (isPending) unconfirmedFailures[paymentHash] = event
                return
            }
            if (isPending) return failPending(paymentHash, event.reason)
            // Before Send's error, as the failure can be an earlier payment's of the invoice that QuickPay still pays.
            // It has no request before QuickPay reserved the invoice, or that of a screen that another one replaced.
            // What QuickPay told before its event is no reason to leave out the failure of a payment that Send made.
            val isToldByQuickPay = outcome.sessionNotified && (outcome.wasQuickPay || attempt == null)
            if (isToldByQuickPay || isQuickPayShown(outcome.requestId)) return
            if (isQuickPayHandling(paymentHash)) return
            if (closeActiveSendForFailedPayment(paymentHash, event.reason)) return
            // Paykit's answer tells the ones it made, but for an Allowance's one, which is left to its request. Send
            // can have paid the invoice of one that failed before.
            val isTold = !isOfSend && (
                pendingPaymentRepo.isEndTold(paymentHash, isPaid = false) ||
                    contactPaymentHash().equals(paymentHash, ignoreCase = true) ||
                    paykitRequests.isAttempted(paymentHash, isPaid = false)
                )
            if (isTold) return
        }
        notifyPaymentFailed(event.reason)
    }

    private suspend fun failPending(paymentHash: String, reason: PaymentFailureReason?) {
        val contact = pendingPaymentRepo.resolve(PendingPaymentResolution.Failure(paymentHash, reason))
        if (shouldNotifyPendingResolution(paymentHash)) notifyPendingPaymentFailed(contact)
    }

    /**
     * Ends the payments left pending although an event said that they failed, once the failure is confirmed. Without
     * that the event can be an earlier attempt's, so a payment that may still go through stays pending.
     */
    private suspend fun endFailedPendingSends() = runSuspendCatching {
        unconfirmedFailures.keys.removeAll { !pendingPaymentRepo.isPending(it) }
        for (paymentHash in unconfirmedFailures.keys) {
            val attempt = lightningAttempts[paymentHash]
            val isLeftPending = {
                lightningAttempts[paymentHash] === attempt && attempt?.isAwaited != true &&
                    pendingPaymentRepo.isPending(paymentHash)
            }
            if (!isLeftPending()) continue
            val isConfirmed = lightningRepo.settledSparkSendEvent(paymentHash) is Event.PaymentFailed
            if (isConfirmed && isLeftPending()) failPending(paymentHash, unconfirmedFailures[paymentHash]?.reason)
        }
    }.onFailure { Logger.warn("Failed to end payments left pending", it, context = TAG) }

    /** Tells the end of a followed payment that Paykit reports first, as the payment's own event would. */
    private fun observePaymentsEndedByPaykit() {
        viewModelScope.launch {
            pendingPaymentRepo.endedByPaykit.collect { (result, contact) ->
                if (!shouldNotifyPendingResolution(result.paymentHash)) return@collect
                when (result) {
                    is PendingPaymentResolution.Success -> notifyPendingPaymentSucceeded(result.paymentHash, contact)
                    is PendingPaymentResolution.Failure -> notifyPendingPaymentFailed(contact)
                }
            }
        }
    }

    private fun shouldNotifyPendingResolution(paymentHash: String): Boolean {
        if (isQuickPayHandling(paymentHash)) return false
        if (_quickPayData.value != null && _currentSheet.value !is Sheet.Send) return true
        return _currentSheet.value !is Sheet.Send || !pendingPaymentRepo.isActive(paymentHash)
    }

    /**
     * Whether Send shows another payment than the Lightning one of [paymentHash], made by QuickPay for the request
     * [quickPayId] if set. One that can't be told to be its own is another.
     */
    private suspend fun isOfAnotherSend(paymentHash: String, quickPayId: String?): Boolean {
        val contactHash = contactPaymentHash()
        if (_currentSheet.value !is Sheet.Send) return false
        val send = _sendUiState.value
        val isContactPayment = activeContactPayment != null
        if (isContactPayment && (!isContactPaymentUnderWay || !send.paysOverLightning())) return true
        val shown = contactHash ?: send.lightningPaymentHash()
            ?: return quickPayId == null || quickPayId != _quickPayData.value?.id
        return !shown.equals(paymentHash, ignoreCase = true)
    }

    /** What the payment that Send makes to a contact is listed by, once Paykit knows it. */
    private suspend fun contactPaymentHash(): String? {
        val (session, attemptId) = contactAttempt ?: return null
        val attempt = paykitRequests.attempt(attemptId) ?: return null
        return shownPayment(attempt).first.takeIf { it.isNotEmpty() && session == sendSession }
    }

    /** Whether a Lightning payment goes out for this send. A swap's one does, and a Spark withdrawal has none. */
    private fun SendUiState.paysOverLightning(): Boolean = payMethod == SendMethod.LIGHTNING && !paykitUsesUsdt &&
        spendingOnchain?.let { it.swapProvider == null } != true

    private fun SendUiState.lightningPaymentHash(): String? =
        decodedInvoice?.takeIf { paysOverLightning() }?.paymentHash?.toHex()

    private fun closeActiveSendForFailedPayment(paymentHash: String, reason: PaymentFailureReason?): Boolean {
        // The payment of a contact's request reports how it ended by itself.
        if (activeContactPayment != null) return false
        if (_currentSheet.value !is Sheet.Send || _sendUiState.value.lightningPaymentHash() != paymentHash) return false

        setSendEffect(
            SendEffect.NavigateToError(
                failure = reason.toSendFailureDetails(
                    context = context,
                    paymentRequest = _sendUiState.value.currentLightningPaymentRequest(),
                ),
            )
        )
        return true
    }

    private fun SendUiState.currentLightningPaymentRequest(): String? {
        if (payMethod != SendMethod.LIGHTNING) return null
        return decodedInvoice?.bolt11 ?: (lnurl as? LnurlParams.LnurlPay)?.data?.supportPaymentRequest()
    }

    private suspend fun handlePaymentReceived(
        event: Event.PaymentReceived,
        receiveSheetToClose: ReceiveSheetContext?,
        walletGeneration: Long?,
    ) {
        val isWalletCurrent = { connectionRecovery.isCurrentGeneration(walletGeneration) }
        if (!isWalletCurrent()) return
        closeSettledReceiveSheet(receiveSheetToClose)
        activityRepo.notifyPaymentActivityChanged()

        runSuspendCatching { presentPaymentReceived(event, isWalletCurrent) }
            .onFailure {
                Logger.warn("Failed to present Lightning receipt for '${event.paymentHash}'", it, context = TAG)
            }
    }

    private fun closeSettledReceiveSheet(context: ReceiveSheetContext?) {
        if (context == null) return
        if (receiveSheetContext !== context || _currentSheet.value !== context.sheet) return
        hideSheet()
    }

    private suspend fun handlePaymentSuccessful(event: Event.PaymentSuccessful) {
        val paymentHash = event.paymentHash
        // It has no failure to come any more, so the next one of its invoice is another payment's.
        failedByEvent.remove(paymentHash, false)
        val quickPay = quickPayRepo.signalCompletion(
            paymentId = event.paymentId,
            paymentHash = paymentHash,
            success = true,
            feePaidMsat = event.feePaidMsat,
        )
        refreshPaymentActivity(paymentHash)
        if (!pendingPaymentRepo.isPending(paymentHash)) {
            val isTold = pendingPaymentRepo.isEndTold(paymentHash, isPaid = true) ||
                paykitRequests.isAutomatic(paymentHash, isPaid = true)
            if (!isTold) notifyPaymentSentOnLightning(event, quickPay.requestId)
            return
        }
        val amountWithFeeSats = quickPaySettledAmountSats(paymentHash, quickPay.isShownByQuickPay, event.feePaidMsat)
        val contact = pendingPaymentRepo.resolve(
            PendingPaymentResolution.Success(
                paymentHash = paymentHash,
                amountWithFeeSats = amountWithFeeSats,
            ),
        )
        if (shouldNotifyPendingResolution(paymentHash)) {
            notifyPendingPaymentSucceeded(paymentHash, contact)
        }
    }

    private fun isQuickPayHandling(paymentHash: String): Boolean {
        if (_quickPayData.value == null || _currentSheet.value !is Sheet.Send) return false
        return _sendUiState.value.decodedInvoice?.paymentHash?.toHex() == paymentHash
    }

    // Its screen shows how the payment ended, also when it is built anew meanwhile.
    private fun isQuickPayShown(requestId: String?): Boolean =
        requestId != null && requestId == _quickPayData.value?.id && _currentSheet.value is Sheet.Send

    private suspend fun refreshPaymentActivity(paymentHash: String) {
        // Spark records its own sends; the node's record of the hash is an earlier attempt that would overwrite it.
        if (lightningRepo.isSparkSend(paymentHash)) return
        runSuspendCatching { activityRepo.handlePaymentEvent(paymentHash) }.onFailure {
            Logger.warn("Failed to refresh payment activity for '$paymentHash'", it, context = TAG)
        }
    }

    private suspend fun quickPaySettledAmountSats(
        paymentHash: String,
        isShownByQuickPay: Boolean,
        feePaidMsat: ULong?,
    ): Long? {
        if (!isShownByQuickPay) return null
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

    private suspend fun notifyTransactionRemoved(event: Event.OnchainTransactionEvicted) {
        if (activityRepo.wasTransactionReplaced(event.txid)) return
        toast(
            type = Toast.ToastType.WARNING,
            title = context.getString(R.string.wallet__toast_transaction_removed_title),
            description = context.getString(R.string.wallet__toast_transaction_removed_description),
            testTag = "TransactionRemovedToast",
        )
    }

    private suspend fun notifyPaymentReceived(event: Event) {
        presentPaymentReceived(event)
    }

    private suspend fun presentPaymentReceived(event: Event, canPresent: () -> Boolean = { true }): Boolean {
        val command = NotifyPaymentReceived.Command.from(event) ?: return false
        val sheet = prepareReceivedSheet(command, canPresent) ?: return false
        if (command is NotifyPaymentReceived.Command.Lightning) {
            val canPresentImmediately = { deferredLightningReceiptIds.isEmpty() && isLightningReceiptSlotFree() }
            val presented = presentLightningReceivedSheet(command, sheet) { canPresent() && canPresentImmediately() }
            if (!presented && !canPresentImmediately() && canPresent()) {
                deferLightningReceivedSheet(command, canPresent)
            }
        } else {
            notifyPaymentReceivedHandler.present(command, canPresent) { showTransactionSheet(sheet, canPresent) }
        }
        return true
    }

    private suspend fun prepareReceivedSheet(
        command: NotifyPaymentReceived.Command,
        canPresent: () -> Boolean,
    ): NewTransactionSheetDetails? {
        if (!canPresent()) return null
        if (migrationService.isShowingMigrationLoading.value || migrationService.needsPostMigrationSync()) return null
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

    private fun notifyTransactionUnconfirmed() = toast(
        type = Toast.ToastType.WARNING,
        title = context.getString(R.string.wallet__toast_transaction_unconfirmed_title),
        description = context.getString(R.string.wallet__toast_transaction_unconfirmed_description),
        testTag = "TransactionUnconfirmedToast",
    )

    private suspend fun notifyTransactionReplaced(event: Event.OnchainTransactionReplaced) {
        val isReceive = activityRepo.isReceivedTransaction(event.txid)
        if (activityRepo.isLocalRbfBoost(event.txid)) return
        toast(
            type = Toast.ToastType.INFO,
            title = when (isReceive) {
                true -> R.string.wallet__toast_received_transaction_replaced_title
                else -> R.string.wallet__toast_transaction_replaced_title
            }.let { context.getString(it) },
            description = when (isReceive) {
                true -> R.string.wallet__toast_received_transaction_replaced_description
                else -> R.string.wallet__toast_transaction_replaced_description
            }.let { context.getString(it) },
            testTag = when (isReceive) {
                true -> "ReceivedTransactionReplacedToast"
                else -> "TransactionReplacedToast"
            },
        )
    }

    // As for the others that tell how a payment ended whose screen is gone, a message about another one waits, also one
    // with the same words.
    private fun notifyPendingPaymentSucceeded(
        payment: String?,
        contact: Toast.EarlierPayment? = null,
    ) = PendingPaymentNotification.success(context).let {
        toast(
            type = Toast.ToastType.LIGHTNING,
            title = it.title,
            description = it.body,
            testTag = "PendingPaymentSucceededToast",
            earlierPayment = contact,
            replaceKey = payment,
            interruptible = false,
        )
    }

    private fun notifyPendingPaymentFailed(
        contact: Toast.EarlierPayment? = null,
    ) = PendingPaymentNotification.error(context).let {
        toast(
            type = Toast.ToastType.ERROR,
            title = it.title,
            description = it.body,
            testTag = "PendingPaymentFailedToast",
            earlierPayment = contact,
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

    private fun notifySendPending(description: String) = toast(
        type = Toast.ToastType.INFO,
        title = context.getString(R.string.wallet__send_pending__nav_title),
        description = description,
        testTag = "SendPendingToast",
    )

    private fun notifySendUnresolved(refusalReason: String? = null) = notifySendPending(
        refusalReason?.let { context.getString(R.string.wallet__send_pending__refusal, it) }
            ?: context.getString(R.string.hardware__send_broadcast_uncertain_text)
    )

    private fun notifyBlockedByEarlierSend() = toast(
        type = Toast.ToastType.ERROR,
        title = context.getString(R.string.wallet__error_sending_title),
        description = context.getString(R.string.wallet__send_pending__blocked_new_send),
        testTag = "SendBlockedToast",
    )

    private fun notifyOnchainSent(payment: String?) = toast(
        type = Toast.ToastType.SUCCESS,
        title = context.getString(R.string.wallet__send_sent),
        testTag = "SendSucceededToast",
        replaceKey = payment,
        interruptible = false,
    )

    private suspend fun notifyPaymentSentOnLightning(
        event: Event.PaymentSuccessful,
        quickPayId: String?,
    ): Result<Activity> {
        val paymentHash = event.paymentHash
        // TODO Temporary solution while LDK node doesn't return the sent value in the event
        return activityRepo.findActivityByPaymentId(
            paymentHashOrTxId = paymentHash,
            type = ActivityFilter.LIGHTNING,
            txType = PaymentType.SENT,
            retry = true
        ).onSuccess { activity ->
            // A payment made for Paykit shows what was paid, as the answer to it does, without the routing fee.
            val sats = paykitRequests.lightningAmountSats(paymentHash) ?: activity.totalValue()
            val isMadeByPaykit = paykitRequests.isAttempted(paymentHash, isPaid = true)
            // Last, as another send can open meanwhile.
            val isReplaced = isOfAnotherSend(paymentHash, quickPayId)
            // Paykit's outcome tells one of its own that Send doesn't show.
            if (isReplaced && isMadeByPaykit) return@onSuccess
            onSendSuccess(
                NewTransactionSheetDetails(
                    type = NewTransactionSheetType.LIGHTNING,
                    direction = NewTransactionSheetDirection.SENT,
                    paymentHashOrTxId = event.paymentHash,
                    sats = sats.toLong(),
                ),
                isReplaced = isReplaced,
            )
        }.onFailure {
            Logger.warn("Failed displaying sheet for event: $event", it, context = TAG)
        }
    }

    // endregion

    // region send

    private fun observeSendEvents() {
        viewModelScope.launch {
            sendEvents.mapNotNull {
                if (it.isCurrent()) return@mapNotNull it.event
                if (it.event is SendEvent.AmountContinue) amountContinuePending = false
                null
            }.collect {
                // It runs beside the events, and what the user did since goes on instead.
                speedAndFeeJob?.cancel()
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
                        SendEvent.AmountReset -> resetAmountInput()
                        SendEvent.AmountContinue -> try {
                            onAmountContinue()
                        } finally {
                            amountContinuePending = false
                        }
                        SendEvent.PaymentMethodSwitch, is SendEvent.PaymentMethodSelect -> {
                            val requested = (it as? SendEvent.PaymentMethodSelect)?.source
                            if (!waitForFundingSource(requested)) onPaymentMethodSwitch(requested)
                        }

                        is SendEvent.FundingSourceReady -> onFundingSourceReady(it)
                        is SendEvent.CoinSelectionContinue -> onCoinSelectionContinue(it.utxos)

                        is SendEvent.CommentChange -> Unit // Applied in setSendEvent

                        // Beside the other events, so a swipe made meanwhile doesn't wait behind it.
                        SendEvent.SpeedAndFee -> speedAndFeeJob = viewModelScope.launch { onSpeedAndFeeClick() }
                        is SendEvent.SwipeToPay -> onSwipeToPay(it.session)
                        SendEvent.StartInitialSubscriptionPayment -> onStartInitialSubscriptionPayment()
                        SendEvent.CancelInitialSubscriptionPayment -> onCancelInitialSubscriptionPayment()
                        is SendEvent.ConfirmAmountWarning -> onConfirmAmountWarning(it.warning)
                        SendEvent.DismissAmountWarning -> onDismissAmountWarning()
                        is SendEvent.EstimateMaxRoutingFee -> estimateMaxAmountRoutingFee(it)

                        SendEvent.PayConfirmed -> onConfirmPay()
                        SendEvent.ClearPayConfirmation -> _sendUiState.update { s -> s.copy(shouldConfirmPay = false) }
                        SendEvent.CancelPayConfirmation -> isSwipeUnchecked = true
                        SendEvent.BackToAmount -> setSendEffect(SendEffect.PopBack(SendRoute.Amount))
                        SendEvent.NavToAddress -> setSendEffect(SendEffect.NavigateToAddress)
                        SendEvent.Contacts -> {
                            cancelSendVisitScan()
                            hasLeftSendRecipient = true
                            setSendEffect(
                                if (PaykitFeatureFlags.canPayContacts(settingsStore.isPaykitSwitchOn.first())) {
                                    SendEffect.NavigateToContacts
                                } else {
                                    SendEffect.NavigateToComingSoon
                                },
                            )
                        }
                    }
                } catch (_: CancellationException) {
                    currentCoroutineContext().ensureActive()
                }
            }
        }
    }

    private suspend fun onSpeedAndFeeClick() {
        if (_sendUiState.value.isRetainedHardwarePayment) return
        val tap = currentCoroutineContext().job
        val swiped = swipedSend
        val screen = sendScreen

        // A payment swiped, a balance picked, a review left or anything else tapped since the tap goes on instead.
        fun isStillReviewed(): Boolean {
            val state = _sendUiState.value
            // Without an address it is only a Lightning payment, which has no speed: its fee row can't be tapped.
            val isLightningOnly = state.payMethod == SendMethod.LIGHTNING && state.address.isEmpty()
            return tap.isActive && screen == sendScreen && swiped === swipedSend && !isSendApprovalPending.value &&
                fundingSourceSwitch != sendSession && !isLightningOnly
        }
        // A speed picked for a Lightning payment moves it to Savings.
        if (!isStillReviewed() || staysOnLightning() || !isStillReviewed()) return
        updateCanSwitchWallet()
        if (_sendUiState.value.onchainFeeUi.estimates.isEmpty()) {
            val generation = sendStateGeneration
            val walletGeneration = connectionRecovery.currentGeneration()
            launchOnchainFeeRefresh(generation, walletGeneration) {
                // The refresh this one replaces may not have checked the maximum yet.
                refreshMaxSendOnchain()
                refreshOnchainFeeUi(walletGeneration)
                val refreshJob = currentCoroutineContext().job
                setSendEffect(SendEffect.NavigateToFee) {
                    refreshJob.isActive && generation == sendStateGeneration && isStillReviewed() &&
                        connectionRecovery.isCurrentGeneration(walletGeneration)
                }.join()
            }?.join()
        } else {
            setSendEffect(SendEffect.NavigateToFee) { isStillReviewed() }.join()
        }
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
        val isAuthUrl = PubkyAuthRequest.isProtocolUrl(valueWithoutSpaces)
        // Without the space between them, part of a Pubky key and a word could read as another key.
        val keepsSpaces = !isAuthUrl && PubkyPublicKeyFormat.canBecomeKey(valueWithoutSpaces) &&
            PubkyPublicKeyFormat.normalized(value) == null

        // Update text immediately, reset validity until validation completes
        _sendUiState.update {
            it.copy(
                addressInput = if (keepsSpaces) value else valueWithoutSpaces,
                isAddressInputValid = false,
            )
        }

        // Cancel pending validation
        addressValidationJob?.cancel()

        // Skip validation for empty input
        if (valueWithoutSpaces.isEmpty()) return

        if (isAuthUrl) return

        if (PubkyPublicKeyFormat.normalized(valueWithoutSpaces) != null) {
            // A Pubky key opens its contact, which comes with Paykit payments; Continue routes it only then.
            if (keepsSpaces || !PaykitFeatureFlags.arePaymentsAvailable) return
            addressValidationJob = viewModelScope.launch {
                // A hardware wallet pays on-chain only, so it refuses a contact as any other target it can't pay.
                if (activeHardwareWalletId != null) {
                    delay(ADDRESS_VALIDATION_DEBOUNCE_MS)
                    return@launch showHardwareOnchainOnlyValidationError()
                }
                if (arePaykitPaymentsOn()) _sendUiState.update { it.copy(isAddressInputValid = true) }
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
            showOwnInvoiceValidationError()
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
                awaitFirstNodeRun(invoice.amountSatoshis)
                waitForUsableChannels(amountSats = invoice.amountSatoshis)
                lightningRepo.syncState()
            }
            if (invoice.isOwnSparkInvoice()) {
                showOwnInvoiceValidationError()
                return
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

    private fun showOwnInvoiceValidationError() = showAddressValidationError(
        titleRes = R.string.other__pay_self_invoice_title,
        descriptionRes = R.string.other__pay_self_invoice_description,
        testTag = "SelfPaymentToast",
    )

    private suspend fun validateOnChainAddress(invoice: OnChainInvoice) {
        val validatedAddress = runCatching { coreService.validateBitcoinAddress(invoice.address) }
            .getOrElse {
                showAddressValidationError(
                    titleRes = R.string.other__scan_err_decoding,
                    descriptionRes = R.string.wallet__error_invalid_bitcoin_address,
                    testTag = "InvalidAddressToast",
                )
                return
            }

        if (NetworkValidationHelper.isNetworkMismatch(validatedAddress.network.toLdkNetwork(), Env.network)) {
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
        } ?: walletRepo.balanceState.value.maxSendOnchainSats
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

        // Savings cached until the node syncs can predate a deposit: Continue checks it after the sync. Once synced,
        // the published balance can still lag the node's, so a refusal reads the node's balances first.
        val isCachedSavings = hardwareWalletId == null &&
            (!hasSyncedSavings() || lightningRepo.lightningState.value.isSyncingWallet)
        val refusesSavings = maxSendOnchain == 0uL || invoice.amountSatoshis > maxSendOnchain
        if (hardwareWalletId == null && refusesSavings && !isCachedSavings) {
            walletRepo.syncBalances()
            // syncBalances swallows a cancellation, such as the input being cleared meanwhile
            currentCoroutineContext().ensureActive()
            maxSendOnchain = maximumAvailableOnchainSats(walletRepo.balanceState.value.maxSendOnchainSats, null)
        }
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
     * the node nor its channels. It is asked first, since a payment in flight can outlast its invoice. [onAsked] gets
     * what [wasSentBefore] says of an invoice that can't be paid now.
     */
    private suspend fun extractViableLightningInvoice(
        params: Map<String, String>?,
        walletGeneration: Long? = connectionRecovery.currentGeneration(),
        onAsked: (wasSentBefore: Boolean?) -> Unit = {},
        replaysOpenQuickPay: suspend (LightningInvoice) -> Boolean = { false },
    ): LightningInvoice? =
        decodeLightningParam(params).also { requireCurrentPaymentPreparation(walletGeneration) }
            ?.takeIf { lnInv ->
                val isReplay = replaysOpenQuickPay(lnInv)
                requireCurrentPaymentPreparation(walletGeneration)
                if (isReplay) return@takeIf true
                if (lnInv.isExpired) return@takeIf lnInv.isKeptUnpayable(walletGeneration, onAsked)
                val isOwnInvoice = lnInv.isOwnInvoice()
                requireCurrentPaymentPreparation(walletGeneration)
                if (isOwnInvoice) {
                    Logger.debug(
                        "Skipped own lightning invoice in unified URI, defaulting to onchain",
                        context = TAG,
                    )
                    return@takeIf false
                }
                awaitFirstNodeRun(lnInv.amountSatoshis.coerceAtLeast(1u))
                waitForUsableChannels(walletGeneration, lnInv.amountSatoshis.coerceAtLeast(1u))
                // The waits can outlast the invoice
                if (lnInv.hasExpiredByNow()) {
                    return@takeIf lnInv.isKeptUnpayable(walletGeneration, onAsked)
                }
                val isOwnSparkInvoice = lnInv.isOwnSparkInvoice()
                requireCurrentPaymentPreparation(walletGeneration)
                if (isOwnSparkInvoice) {
                    Logger.debug("Skipped own Spark invoice in unified URI, defaulting to onchain", context = TAG)
                    return@takeIf false
                }
                val canSend = lightningRepo.canSend(lnInv.amountSatoshis.coerceAtLeast(1u))
                if (!canSend) {
                    // An earlier payment of the invoice can hold or have spent what is missing
                    if (lnInv.isKeptUnpayable(walletGeneration, onAsked)) return@takeIf true
                    val nodeState = lightningRepo.lightningState.value.nodeLifecycleState
                    if (nodeState is NodeLifecycleState.Stopped) {
                        Logger.debug(
                            "Node stopped, optimistically including LN invoice in unified QR",
                            context = TAG,
                        )
                        return@takeIf true
                    }
                }
                return@takeIf canSend
            }

    /** Whether the invoice stays the way to pay its unified code though it can't be paid, as it may be sent before. */
    private suspend fun LightningInvoice.isKeptUnpayable(
        walletGeneration: Long?,
        onAsked: (wasSentBefore: Boolean?) -> Unit,
    ): Boolean {
        val wasSentBefore = wasSentBefore()
        requireCurrentPaymentPreparation(walletGeneration)
        onAsked(wasSentBefore)
        if (wasSentBefore == false) {
            Logger.debug("Unified invoice is expired or can't be paid using LN now", context = TAG)
            return false
        }
        return true
    }

    /**
     * Whether this wallet created the invoice: the node is its payee, or it pays the wallet's Spark balance, which
     * the phone and a paired watch share. On a cold start the node id is known only once the node runs, so that wait
     * is shown. Spark reads its address in an invoice only once it is connected, so whoever waits for it afterwards
     * asks [isOwnSparkInvoice] again.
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

    /** The invoice of a code, which nothing is fetched for: anything else in its Lightning part is left out. */
    private suspend fun decodeBolt11Param(params: Map<String, String>?): LightningInvoice? =
        params?.takeIf { code -> code["lightning"]?.let { isBolt11Invoice(decoderInput(it)) } == true }
            ?.let { decodeLightningParam(it) }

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
    ) {
        _sendUiState.update { it.copy(isAddressInputValid = false) }
        var description = context.getString(descriptionRes)
        descriptionArgs.forEach { (key, value) ->
            description = description.replace("{$key}", value)
        }
        toast(
            type = Toast.ToastType.ERROR,
            title = context.getString(titleRes),
            description = description,
            testTag = testTag,
        )
    }

    private fun launchScan(
        source: ScanSource,
        data: String,
        startDelay: Duration = Duration.ZERO,
        routePubkyKeys: Boolean = false,
        preserveUntilComplete: Boolean = false,
        allowPubkyAuth: Boolean = isMainScanner,
        suppressQuickPay: Boolean = false,
        walletGeneration: Long? = connectionRecovery.currentGeneration(),
        receiptAdmission: Deferred<Boolean>? = null,
        receiptAtStart: Long? = receiptVisit.takeUnless { isReceiptVisible },
        linkSignIn: PubkySignIn? = null,
        timesAppWasLeft: Int = pubkyRepo.timesAppWasLeft,
    ): Job? {
        if (!connectionRecovery.isCurrentGeneration(walletGeneration)) return null
        if (isUsdtPaymentInput(data.trim()) && hasActiveUsdtSend()) return null
        val contactSource = ContactScanSource(sheetVisit, currentSheet.value, receiptAtStart)
        val admission = receiptAdmission ?: viewModelScope.async(start = CoroutineStart.LAZY) {
            isWalletReadyForSend(walletGeneration)
        }
        val deferrable = DeferredScan(
            source = source,
            data = data,
            startDelay = startDelay,
            routePubkyKeys = routePubkyKeys,
            allowPubkyAuth = allowPubkyAuth,
            suppressQuickPay = suppressQuickPay,
            walletGeneration = walletGeneration,
            admission = admission,
            receiptAtStart = receiptAtStart,
            linkSignIn = linkSignIn,
            timesAppWasLeft = timesAppWasLeft,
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
        val scanId = scanLogId(data)
        val isSameActiveScan = walletGeneration == scheduled?.walletGeneration &&
            normalized == scheduled?.normalizedInput &&
            !(deferrable.opensContact() && scheduled.noLongerOpensContact(receiptAtStart, linkSignIn)) &&
            scheduled.job.isActive
        if (isSameActiveScan) {
            Logger.info("Skipping duplicate scan from '${source.label}': '$scanId'", context = TAG)
            if (receiptAdmission == null) admission.cancel()
            return null
        }

        if (scheduled?.job?.isActive == true && scheduled.mustComplete) {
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
            if (!admission.await() || !canReadScan(deferrable)) return@launch
            scanMutex.withLock {
                try {
                    if (!canReadScan(deferrable)) return@withLock
                    var awaitedContacts: AwaitedContacts? = null
                    val job = coroutineContext.job
                    val onSignIn: (PubkySignIn?) -> Unit = { adopted ->
                        scheduledScan?.takeIf { it.job == job }?.linkSignIn = adopted
                    }
                    if (!awaitPubkyDeeplinkInitialization(deferrable, onSignIn) { awaitedContacts = it }) {
                        return@withLock
                    }
                    if (!canReadScan(deferrable)) return@withLock
                    if (deferLockedScan(deferrable, awaitedContacts?.signIn)) return@withLock
                    if (startDelay > Duration.ZERO) delay(startDelay)
                    scanLockGeneration = lockAtStart
                    handleScan(deferrable, contactSource, awaitedContacts)
                } finally {
                    scanLockGeneration = null
                    hidePubkyAuthWaitToast()
                }
            }
        }
        val nextScheduledScan = ScheduledScan(
            job = nextJob,
            normalizedInput = normalized,
            mustComplete = preserveUntilComplete,
            walletGeneration = walletGeneration,
            receiptAtStart = receiptAtStart,
            linkSignIn = linkSignIn,
        )

        scheduledScan = nextScheduledScan
        nextJob.invokeOnCompletion {
            admission.cancel()
            if (scheduledScan === nextScheduledScan) scheduledScan = null
            if (nextJob.isCancelled) return@invokeOnCompletion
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

    /**
     * Whether a contact of this scan no longer opens, so the same one read again is a new scan: a receipt came after
     * it, the sign-in its link was for has ended, or the link is read again under one this scan doesn't have.
     */
    private fun ScheduledScan.noLongerOpensContact(receiptNow: Long?, signInNow: PubkySignIn?) =
        receiptAtStart != receiptNow || linkSignIn?.let { pubkyRepo.isCurrent(it) } == false ||
            signInNow != null && signInNow != linkSignIn

    private fun DeferredScan.opensContact(): Boolean {
        if (!routePubkyKeys) return false
        val uri = data.toUri()
        val key = if (PubkyContactLink.matches(uri)) PubkyContactLink.publicKey(uri) else data.removeLightningSchemes()
        return key?.let { PubkyPublicKeyFormat.normalized(it) } != null
    }

    private fun hasActiveUsdtSend(): Boolean = usdtRepo.isSendPresented

    private suspend fun awaitPubkyDeeplinkInitialization(
        scan: DeferredScan,
        onSignIn: (PubkySignIn?) -> Unit = {},
        onContactsLoaded: (AwaitedContacts) -> Unit = {},
    ): Boolean {
        if (scan.source != ScanSource.DEEPLINK) return true
        val data = scan.data
        val allowPubkyAuth = scan.allowPubkyAuth
        val uri = data.toUri()
        val isContactLink = PubkyContactLink.matches(uri)
        if (isContactLink) {
            if (PubkyContactLink.publicKey(uri) == null) return true
        } else if (!allowPubkyAuth || !PubkyAuthRequest.isProtocolUrl(data)) {
            return true
        }

        // Preserve an existing session across the queue. A cold link can still take the restored identity.
        var waitedSignIn = if (isContactLink) pubkyRepo.currentSignIn() else null
        if (scan.linkSignIn != null && scan.linkSignIn != waitedSignIn) return false
        onSignIn(waitedSignIn)
        val lockBeforeWait = lockGeneration
        fun deferContactLink(lockedSince: Long? = null) =
            isContactLink && deferLockedScan(scan, waitedSignIn, lockedSince)

        if (!PubkyAuthRequest.isSignupUrl(data) || PubkyAuthRequest.isGrantSignupUrl(data)) {
            if (!isContactLink && !showPubkyAuthWaitToastIfRestoring(scan.walletGeneration)) return false
            val timeout = if (isContactLink) PubkyService.AUTHORIZATION_TIMEOUT else PUBKY_AUTH_DEEPLINK_TIMEOUT
            // Locked before the wait starts: it waits for the unlock instead, so nothing waits behind the lock.
            if (deferContactLink()) return false
            val isInitializationReady = withTimeoutOrNull(timeout) {
                pubkyRepo.awaitInitialization()
                if (!isContactLink) awaitPubkyAuthIdentity()
                waitedSignIn = waitedSignIn ?: pubkyRepo.currentSignIn()
                onSignIn(waitedSignIn)
                val key = PubkyContactLink.publicKey(uri)
                awaitContactDataForDeeplink(isContactLink, key, waitsForUseSince = scan.timesAppWasLeft)
            } ?: false
            // The user signed out or switched identity meanwhile, even once the wait ended: the link was for the
            // identity that left.
            if (isContactLink && waitedSignIn?.let { pubkyRepo.isCurrent(it) } == false) {
                Logger.info("Dropped a contact link after the Pubky sign-in ended", context = TAG)
                return false
            }
            if (isContactLink && isInitializationReady) onContactsLoaded(AwaitedContacts(waitedSignIn))
            // Locked meanwhile, even if unlocked again by now: no toast; the scan is deferred here, so it tries again
            // once unlocked.
            if (!isInitializationReady && deferContactLink(lockedSince = lockBeforeWait)) return false
            if (!isInitializationReady) {
                Logger.warn("Failed to initialize Pubky deeplink", context = TAG)
                if (!isContactLink) {
                    hidePubkyAuthWaitToast()
                    showPubkyIdentityUnavailableToast(scan.walletGeneration)
                    return false
                }
                showContactLinkError(scan.walletGeneration, waitedSignIn)
                return false
            }
        }
        // Locked during the wait: the link waits for the unlock instead of a toast over the lock screen.
        if (deferContactLink()) return false
        if (!isPaykitUiEnabledFromSettings() || !walletRepo.walletExists()) return false
        // As for a scan: the own key opens the profile, a known contact its detail and a new key the add.
        val key = PubkyContactLink.publicKey(uri)?.takeIf { isContactLink }
            ?: return canPrepareSend(scan.walletGeneration)
        return pubkyKeyRoute(key, scan.walletGeneration) != PubkyKeyRoute.Dropped
    }

    private suspend fun showContactLinkError(walletGeneration: Long?, signIn: PubkySignIn?) {
        actIfCurrent(walletGeneration) {
            // A sign-in restored during the wait is no other one.
            if (!_isAuthenticated.value || hasDeferredScan()) return@actIfCurrent
            if (signIn != null && !pubkyRepo.isCurrent(signIn)) return@actIfCurrent
            ToastEventBus.send(
                type = Toast.ToastType.ERROR,
                title = context.getString(R.string.other__scan_err_decoding),
                description = context.getString(R.string.other__scan__error__generic),
            )
        }
    }

    /** Where a scanned or linked pubky [key] opens; dropped once the wallet changed from [walletGeneration]. */
    @VisibleForTesting
    internal suspend fun pubkyKeyRoute(
        key: String,
        walletGeneration: Long?,
        isPaykitEnabled: Boolean? = null,
    ): PubkyKeyRoute {
        val route = resolvePastedPubkyRoute(
            input = key,
            // While the session restore waits, as offline, the stored identity's key still opens the profile.
            ownPublicKey = pubkyRepo.publicKey.value ?: pubkyRepo.storedIdentityPublicKey(),
            contacts = pubkyRepo.contacts.value,
            isPaykitEnabled = isPaykitEnabled ?: arePaykitPaymentsOn(),
        )
        // After the last wait, so a wallet changed meanwhile gets nothing of this key.
        if (!isWalletReadyForSend(walletGeneration)) return PubkyKeyRoute.Dropped
        return route?.let { PubkyKeyRoute.Open(it) } ?: PubkyKeyRoute.None
    }

    private suspend fun awaitPubkyAuthIdentity() {
        while (pubkyRepo.awaitIdentityReady() == PubkyIdentityReadiness.Unavailable) {
            if (isOnline.value == ConnectivityState.CONNECTED && pubkyRepo.localIdentityPublicKey() != null) {
                Logger.debug("Continuing sign-in link with the stored Pubky key", context = TAG)
                return
            }
            delay(PUBKY_AUTH_DEEPLINK_RETRY_INTERVAL)
            isOnline.first { it == ConnectivityState.CONNECTED }
            Logger.debug("Retrying Pubky session restore for a sign-in link", context = TAG)
        }
    }

    private suspend fun awaitContactDataForDeeplink(
        isContactLink: Boolean,
        key: String?,
        waitsForUseSince: Int? = null,
    ): Boolean {
        if (!isContactLink || pubkyRepo.publicKey.value == null || !arePaykitPaymentsOn()) return true
        // The user's own key opens the profile, which needs no contacts: a closed or offline wallet never stops it.
        if (PubkyPublicKeyFormat.matches(key?.let(PubkyPublicKeyFormat::canonicalized), pubkyRepo.publicKey.value)) {
            return true
        }
        // The contacts Bitkit keeps itself need no wallet.
        if (pubkyRepo.keepsRingContacts()) return pubkyRepo.refreshContacts()
        // On a cold start the link arrives before the wallet opens after the node; the link's timeout bounds this.
        if (!awaitContactsAvailable(waitsForUseSince)) return false
        // Ring contacts kept for the identity move onto the open wallet first, so a saved one opens as a contact.
        pubkyRepo.awaitContactsRead()
        return pubkyRepo.refreshContacts()
    }

    // Only a link waits until the wallet may be open. It gives up in recovery, behind the wipe gate, or once the app
    // locks, as the link then waits for the unlock.
    private suspend fun awaitContactsAvailable(waitsForUseSince: Int?): Boolean {
        if (waitsForUseSince == null) return pubkyRepo.awaitContactsAvailable()
        return merge(
            flow { emit(pubkyRepo.awaitContactsAvailable(waitsForUseSince)) },
            combine(
                lightningRepo.isRecoveryMode,
                wipeCoordinator.state,
                _isAuthenticated,
            ) { isRecovery, wipe, isUnlocked -> isRecovery || wipe.isGateUp || !isUnlocked }
                .filter { it }
                .map { false },
        ).first()
    }

    private suspend fun isPaykitUiEnabledFromSettings() =
        PaykitFeatureFlags.isUiEnabled(settingsStore.isPaykitEnabled.first())

    private suspend fun arePaykitPaymentsOn() =
        PaykitFeatureFlags.arePaymentsOn(settingsStore.isPaykitSwitchOn.first())

    // region Payment requests

    /** How many incoming payment requests the user can pay now. */
    val payableRequestCount: StateFlow<Int> =
        paymentRequestPresenter.payableCount.stateIn(viewModelScope, SharingStarted.Eagerly, 0)

    private fun observePaymentRequests() {
        // Every change presents a new payable request when nothing else is on screen, as master does after each
        // refresh. Each check runs to its end before the next change is read.
        viewModelScope.launch { paymentRequestPresenter.changes.collect { presentNextPaymentRequest() } }
        viewModelScope.launch { paymentRequestPresenter.changes.collect { closeEndedRequestReview() } }
        // A wallet that can't be read tells of no change at the deadline of the request under review.
        viewModelScope.launch {
            currentSheet.map { (it as? Sheet.Send)?.request }.distinctUntilChanged().collectLatest { request ->
                val expiresAtMs = request?.expiresAtMs ?: return@collectLatest
                var leftMs = expiresAtMs - clock.nowMs()
                if (leftMs <= 0) return@collectLatest
                // A wait can end a little early, or after the clock was set back.
                while (leftMs > 0) {
                    delay(leftMs)
                    leftMs = expiresAtMs - clock.nowMs()
                }
                // On its own, as it closes the sheet, which ends this wait.
                viewModelScope.launch { closeEndedRequestReview() }
            }
        }
        // A payment recorded before its request was known gets its payer, as on master after each refresh.
        viewModelScope.launch { paymentRequestPresenter.changes.collect { activityRepo.backfillPaykitContacts() } }
        viewModelScope.launch { paymentRequestPresenter.expired.collect(::toastExpiredPaymentRequests) }
        // Unlocking presents, like coming to the foreground.
        viewModelScope.launch { isAuthenticated.filter { it }.collect { presentNextPaymentRequest() } }
        // A closing sheet presents the next request, as on master, once it has slid out: none opens into it before.
        viewModelScope.launch {
            var last: Sheet? = null
            currentSheet.collect { sheet ->
                if (sheet == null && last != null) {
                    sheetsSlidingOut.incrementAndGet()
                    launch {
                        try {
                            delay(SCREEN_TRANSITION_DELAY)
                        } finally {
                            sheetsSlidingOut.decrementAndGet()
                        }
                        presentNextPaymentRequest()
                    }
                }
                last = sheet
            }
        }
        viewModelScope.launch {
            var isFirst = true
            var last: PubkySignIn? = null
            pubkyRepo.signIn.collect { signIn ->
                // A sign-out, or a sign-in with none between, as a switch or a same-key adoption, leaves nothing of
                // the last. The session restored at launch, or a sign-in after a sign-out, follows no shown request.
                if (!isFirst && (signIn == null || last != null)) {
                    keyToldExpired = null
                    paymentRequestPresenter.reset()
                }
                isFirst = false
                last = signIn
            }
        }
    }

    /**
     * Opens the next payable request not shown before, with the wallet open and nothing else on screen. Called as the
     * app comes to the foreground.
     */
    fun presentIncomingPaymentRequest() {
        viewModelScope.launch { presentNextPaymentRequest() }
    }

    fun showPaymentRequests() = showSheet(Sheet.PaymentRequests)

    private fun toastExpiredPaymentRequests(expired: List<PaykitIncomingRequest>) {
        // The opened request gives its own feedback.
        val opened = (currentSheet.value as? Sheet.Send)?.request?.key
        // Its review may have closed and said so before this.
        if (expired.all { it.key == opened || it.key == keyToldExpired }) return
        toast(
            type = Toast.ToastType.ERROR,
            title = context.getString(R.string.wallet__payment_request),
            description = context.getString(R.string.wallet__payment_request_expired),
            testTag = "PaymentRequestExpiredToast",
        )
    }

    private suspend fun presentNextPaymentRequest() {
        if (!arePaykitPaymentsOn()) return
        if (!walletRepo.walletExists()) return
        paymentRequestPresenter.presentNext(
            areAllowancesOn = { settingsStore.areAllowancesEnabled.first() },
            canPresent = ::canPresentPaymentRequest,
        ) {
            when (it) {
                is PaykitNextToOpen.Allowance -> showSheet(Sheet.Allowance(AllowanceRoute.Review(it.allowance.id)))
                is PaykitNextToOpen.Subscription ->
                    showSheet(Sheet.Subscription(SubscriptionRoute.Review(it.subscription.id)))

                // Without its ways it is the one of a notification the user tapped. That waited for a deletion too, but
                // it is presented only once, so nothing would bring it back from here.
                is PaykitNextToOpen.Request -> openPaymentRequest(
                    request = it.request,
                    tags = persistentListOf(),
                    known = it.destinations,
                    opensByItself = it.destinations != null,
                )

                is PaykitNextToOpen.Gone -> toastGoneRequest(it.request)
                is PaykitNextToOpen.GoneOffer -> toastGoneOffer(it.kind)
            }
        }
    }

    /**
     * Opens [request] on the Send confirmation, which shows it at once and its payment details as soon as Paykit has
     * them. One that can't be paid says why.
     */
    fun openPaymentRequest(request: PaykitIncomingRequest, tags: ImmutableList<String> = persistentListOf()) =
        openPaymentRequest(request, tags, known = null)

    /**
     * Pays what a subscription accepted in the sheet [from] starts with, in that sheet's place. The swipe there
     * approved it too, so it goes out by itself at the price the subscription said. Anything else is reviewed first,
     * and so is one that failed. Once that sheet closed, or another took its place, the payment opens for review like
     * every other due one, when no sheet is open. The same goes once [isWanted], asked last before it takes that place,
     * says that the sheet gave up on it, and [onNotOpened] tells the sheet when it can't take it.
     */
    fun openFirstPayment(
        payment: PaykitFirstPayment,
        from: Sheet.Subscription,
        isWanted: () -> Boolean = { true },
        onNotOpened: () -> Unit = {},
    ) {
        if (currentSheet.value !== from) return
        openPaymentRequest(
            request = payment.request,
            tags = persistentListOf(),
            known = payment.destinations,
            isFirstPayment = true,
            isWanted = isWanted,
            onNotOpened = onNotOpened,
        )
    }

    /**
     * Opens [request] with the ways [known] already, or once Paykit has them. One that [opensByItself] doesn't while
     * the user has a profile deletion open: it wasn't shown then, so it comes up once that is over. For [isWanted] and
     * [onNotOpened] see [openFirstPayment].
     */
    @VisibleForTesting
    internal fun openPaymentRequest(
        request: PaykitIncomingRequest,
        tags: ImmutableList<String>,
        known: List<PaykitDestination>?,
        isFirstPayment: Boolean = false,
        opensByItself: Boolean = false,
        isWanted: () -> Boolean = { true },
        onNotOpened: () -> Unit = {},
    ) {
        val sheet = Sheet.Send(
            route = SendRoute.Confirm,
            request = request,
            isPreparing = true,
            isFirstPayment = isFirstPayment,
        )
        val walletGeneration = connectionRecovery.currentGeneration()
        // A dismissed period is never due again, so none opens by itself. Paykit can open a dismissed request again,
        // and the user can still choose to pay either.
        val dismissedBefore = if (opensByItself && request.isDuePeriod) 0 else paykitRequests.dismissed.value.size
        paymentRequestJob?.cancel()
        paymentRequestJob = viewModelScope.launch {
            showSheet(sheet) {
                // What can change while the wallet is asked last: the deletion, a dismissal and the sheet before it.
                isWalletReadyForSend(walletGeneration) && !(opensByItself && isProfileDeletionOpen) &&
                    request.key !in paykitRequests.dismissed.value.drop(dismissedBefore) && isWanted()
            }
            // From now on no read that only fills a list stands in front of this payment.
            viewModelScope.launch {
                val onScreen = App.currentActivity?.isOnScreen ?: flowOf(false)
                paykitRequests.whileOpen(currentSheet, onScreen) { isSendShowing(request.key) }
            }
            sheetTransitionJob?.join()
            if (currentSheet.value !== sheet) return@launch onNotOpened()
            val destinations = known ?: awaitDestinations(sheet, request) ?: return@launch
            // The subscription's approval said nothing of a payment that may be made already, nor of a destination it
            // couldn't show, so the user reviews those.
            val isApproved = isFirstPayment && known != null && destinations.none { it.isInDoubtSinceLoss }
            val payment = ContactPaymentContext(request.payee, request, destinations, isApproved)
            if (!resetSendState(payment = payment, selectedTags = tags, walletGeneration = walletGeneration)) {
                return@launch
            }
            // Checked last with nothing suspending after it, so a sheet closed meanwhile keeps no payment.
            if (currentSheet.value !== sheet) return@launch
            activeContactPayment = payment
            reviewPaymentRequest(sheet, walletGeneration)
        }
    }

    // Send shows the request [key] names, or is about to.
    private fun isSendShowing(key: String): Boolean {
        // The one about to show first: it is gone only once the current one says it.
        val pending = transitionSheet.takeIf { sheetTransitionJob?.isActive == true }
        return listOf(pending, currentSheet.value).any { (it as? Sheet.Send)?.request?.key == key }
    }

    /** Opens Send to pay [publicKey] an amount the user enters, or says why the contact can't be paid now. */
    fun openContactPayment(publicKey: String) = openContactPayment(publicKey, agreed = null)

    private fun openContactPayment(publicKey: String, agreed: PaykitPayAgain?) {
        if (_openingContact.value != null) return
        payAgain.update { agreed }
        val sheet = currentSheet.value
        val walletGeneration = connectionRecovery.currentGeneration()
        paymentRequestJob?.cancel()
        _openingContact.update { publicKey }
        val job = viewModelScope.launch {
            // Asked before Paykit is, which may wait for the contact's details only because of that payment.
            if (isHeldBack(paykitRequests.contactHold(publicKey, agreed), publicKey)) return@launch
            val opened = PaykitContactPayment.resolve(paykitRequests, publicKey)
            // A contact picked in Send belongs to that visit, and one picked elsewhere opens over nothing else.
            if (currentSheet.value !== sheet || !canPrepareSend(walletGeneration)) return@launch
            when (opened) {
                is PaykitContactPayment.Failure -> toastContactFailure(opened.message)
                is PaykitContactPayment.Open -> enterContactAmount(publicKey, opened.destinations, walletGeneration)
            }
        }
        paymentRequestJob = job
        job.invokeOnCompletion {
            _openingContact.update { null }
            // Without a payment of the contact in Send nothing goes by it any more.
            if (activeContactPayment?.id != publicKey) payAgain.update { null }
        }
    }

    /** Whether [hold] keeps [publicKey] from being paid, which is said then, or asked about with [payAgainPrompt]. */
    private fun isHeldBack(hold: PaykitContactHold?, publicKey: String, isReviewed: Boolean = false): Boolean {
        when (hold) {
            null -> return false
            PaykitContactHold.UnderWay -> toastPaykitRefusal(PaykitRefusal.EARLIER_WAITS, isRequest = false)
            PaykitContactHold.Unknown -> toastPaykitRefusal(PaykitRefusal.REFUSED, isRequest = false)
            // The app tells of the one that went through by itself, as for [leaveReviewOf].
            PaykitContactHold.Over -> Unit
            is PaykitContactHold.Open -> {
                if (isReviewed) payAgain.update { hold.again }
                // The next swipe asks once the app is unlocked.
                if (_isAuthenticated.value) {
                    _payAgainPrompt.update { PayAgainPrompt(publicKey, hold.again, isReviewed) }
                }
            }
        }
        return true
    }

    /** The user goes on after [prompt], to a payment of its own that is reviewed and swiped as any other. */
    fun payContactAgain(prompt: PayAgainPrompt) {
        if (!dismissPayAgainPrompt(prompt)) return
        val agreed = prompt.again.copy(isAgreed = true)
        if (prompt.isReviewed) payAgain.update { agreed } else openContactPayment(prompt.publicKey, agreed)
    }

    /** The user turned [prompt] down. Returns whether it was still asked. */
    fun dismissPayAgainPrompt(prompt: PayAgainPrompt): Boolean = _payAgainPrompt.compareAndSet(prompt, null)

    /**
     * The user looks for the earlier payment of [prompt] first, so the one that waits for it is dropped. Returns
     * whether it was still asked.
     */
    fun leaveForEarlierPayment(prompt: PayAgainPrompt): Boolean {
        if (!dismissPayAgainPrompt(prompt)) return false
        if (isSendSheetShownOrPending()) hideSheet()
        return true
    }

    // What the user agreed to, or is asked, ends with the lock, with the identity that pays, and as soon as the earlier
    // payment has an end. What was asked stays with its Send, whose payment ends once the earlier one went through.
    private fun observeEarlierContactPayments() {
        viewModelScope.launch {
            isAuthenticated.filterNot { it }.collect {
                _payAgainPrompt.update { null }
                payAgain.update { it?.copy(isAgreed = false) }
            }
        }
        viewModelScope.launch {
            paykitWalletService.signedIn.distinctUntilChanged().drop(1).collect {
                _payAgainPrompt.update { null }
                if (payAgain.value != null) closePayingAgain()
            }
        }
        viewModelScope.launch {
            combine(paykitRequests.paymentNews, _payAgainPrompt, payAgain, ::Triple).collect { (news, prompt, asked) ->
                if (prompt != null) {
                    val hasEnded = prompt.again.attemptIds.all { it in news.results }
                    if (hasEnded || prompt.again.hasPaid(news)) dismissPayAgainPrompt(prompt)
                }
                if (asked.hasPaid(news)) closePayingAgain()
            }
        }
    }

    private fun PaykitPayAgain?.hasPaid(news: PaykitPaymentNews): Boolean =
        this?.attemptIds.orEmpty().any { news.results[it] == PaykitMethodAttempt.State.PAID }

    /** Closes the payment opened beside an earlier one, unless it was handed over already. */
    private fun closePayingAgain() {
        if (isContactPaymentUnderWay) return
        cancelContactPaymentOpening()
        if (isPayingAgain()) hideSheet()
    }

    /** Whether Send, shown or about to be, still pays the contact that [payAgain] is about, and nothing else. */
    private fun isPayingAgain(): Boolean {
        val payment = activeContactPayment?.takeIf { it.request == null } ?: return false
        if (PubkyPublicKeyFormat.toBytes(payment.publicKey)?.toHex() != payAgain.value?.payee) return false
        val pending = transitionSheet.takeIf { sheetTransitionJob?.isActive == true }
        val send = (pending ?: currentSheet.value) as? Sheet.Send ?: return false
        if (pending == null && isRecipientStepShown) return false
        return send.request == null && send.route !is SendRoute.Pending
    }

    /** Drops a contact's payment that didn't open yet, as the screen it was picked on was left. */
    fun cancelContactPaymentOpening() {
        if (_openingContact.value != null) paymentRequestJob?.cancel()
    }

    private suspend fun enterContactAmount(
        publicKey: String,
        destinations: List<PaykitDestination>,
        walletGeneration: Long?,
    ) {
        val reachable = destinations.reachable()
        if (reachable.isEmpty()) return rejectHardwarePaymentTarget()
        val sheet = currentSheet.value
        val payment = ContactPaymentContext(publicKey, destinations = reachable)
        val route = readPaykitRoute(payment)
        if (route.isUnanswered) {
            if (currentSheet.value === sheet) toastContactFailure(R.string.wallet__payment_request_identity_unconfirmed)
            return
        }
        // Before the send state changes, so a contact left during this wait leaves the current review as it was.
        awaitRouteBalances(route, walletGeneration)
        if (currentSheet.value !== sheet) return
        val asked = payAgain.value
        if (!resetSendState(payment = payment, walletGeneration = walletGeneration)) return
        if (currentSheet.value !== sheet) return
        activeContactPayment = payment
        payAgain.update { asked }
        requireCurrentPaymentPreparation(walletGeneration)
        refreshUsdtBalance(route)
        applyPaykitRoute(payment, route)
        if (currentSheet.value !== sheet || activeContactPayment !== payment) return
        if (sheet is Sheet.Send) {
            setSendEffect(SendEffect.NavigateToAmount) { canPrepareSend(walletGeneration) }
        } else {
            showSheet(Sheet.Send(SendRoute.Amount)) { canPrepareSend(walletGeneration) }
        }
    }

    /** A hardware wallet's own Send pays on-chain only. */
    private fun List<PaykitDestination>.reachable(): List<PaykitDestination> =
        filter { activeHardwareWalletId == null || it.rail == PaykitMethodAttempt.Rail.ONCHAIN }

    /**
     * Asks Paykit where the amount the user pays a contact goes, which the review shows and paying names: until it was
     * entered only the ways to pay were known. Asks [again] once Paykit says that these changed. A request names its
     * own amount. Null when the payment can't go on, after saying why, or was left.
     */
    private suspend fun previewContactPayment(
        payment: ContactPaymentContext,
        session: Long,
        again: Boolean = false,
    ): ContactPaymentContext? {
        val state = _sendUiState.value
        if (payment.request != null || !again && payment.isPreviewed(state)) return payment
        val amount = state.enteredAmount ?: return null
        val resets = amountResets
        _sendUiState.update { it.copy(isLoading = true) }
        val asked = runSuspendCatching {
            contactWays(payment, amount)
                .reachable()
                .ifEmpty { throw PaykitRequestsError.NoDestination() }
        }
        if (session != sendSession) return null
        _sendUiState.update { it.copy(isLoading = false) }
        if (activeContactPayment !== payment) return null
        // An amount left or changed meanwhile is told nothing, neither where it goes nor that this isn't known.
        if (resets != amountResets || _sendUiState.value.enteredAmount != amount) return null
        val ways = asked.getOrElse {
            Logger.warn("Failed to read where a contact is paid now", it, context = TAG)
            toastContactFailure(paykitRequests.failureMessage(payment.publicKey, it))
            return null
        }
        val previewed = payment.previewed(ways, state)
        if (!previewed.hasSameEndpoints(payment)) {
            val route = readPaykitRoute(previewed)
            if (session != sendSession || activeContactPayment !== payment) return null
            if (route.isUnanswered) {
                toastContactFailure(R.string.wallet__payment_request_identity_unconfirmed)
                return null
            }
            applyPaykitEndpoints(previewed, route)
            payFromSpendingWithoutOnchain(route)
        }
        activeContactPayment = previewed
        return previewed
    }

    /** Where [payment] goes now: at a contact's own details once it was saved, also if it opened at its public ones. */
    private suspend fun contactWays(payment: ContactPaymentContext, amount: Amount): List<PaykitDestination> {
        val key = payment.publicKey
        val ask: suspend (Boolean) -> List<PaykitDestination> = { isPublic ->
            paykitRequests.contactDestinations(key, amount, isPublic, isEntered = true)
        }
        val session = sendSession
        return PaykitContactPayment.stoppingWaits(paykitRequests, isShown = { session == sendSession }) {
            if (payment.isPublic && !paykitRequests.isContact(key)) return@stoppingWaits ask(true)
            PaykitContactPayment.privateWhileSent(paykitRequests, ask)
        }
    }

    /** Savings and hardware wallets pay on-chain only, so without that Spending pays what is left. */
    private fun payFromSpendingWithoutOnchain(route: PaykitRouteUi) = _sendUiState.update {
        if (it.paykitUsesUsdt || route.onchainSats != null || route.lightningSats == null) return@update it
        it.copy(payMethod = SendMethod.LIGHTNING, hardwareWalletId = null, hardwareWalletName = null)
    }

    private fun toastContactFailure(@StringRes message: Int) = toast(
        type = Toast.ToastType.ERROR,
        title = context.getString(R.string.slashtags__error_pay_title),
        description = context.getString(message),
        testTag = "ContactPaymentUnavailableToast",
    )

    /**
     * Reviews a payment that failed again, with the ways there are now: a request may be paid another way or not at all
     * any more, a contact keeps the amount the user entered.
     */
    fun retryContactPayment() {
        val payment = activeContactPayment ?: return
        val request = payment.request
        if (request != null) return openPaymentRequest(request, _sendUiState.value.selectedTags)
        if (currentSheet.value !is Sheet.Send) return
        val session = sendSession
        paymentRequestJob?.cancel()
        paymentRequestJob = viewModelScope.launch {
            if (readContactPaymentAgain(payment, session)) reviewChangedContactPayment(wasLeft = true)
        }
    }

    /** Closes the review of a request that can't be paid any more. A payment under way shows its end itself. */
    private suspend fun closeEndedRequestReview() {
        val request = reviewedRequest() ?: return
        suspend fun read() = runSuspendCatching { paykitRequests.current(request) }
        // Nobody can pay one past its deadline, whatever the list says, which can wait long behind another call.
        val listed = if (isPastExpiry(request)) withTimeoutOrNull(EXPIRED_REQUEST_READ_TIMEOUT) { read() } else read()
        val current = listed?.getOrNull()
        // Until then a list that can't be read closes nothing; one without the request does, unless it may be among the
        // records Paykit can't open right now.
        if (!isPastExpiry(request) && current == null) {
            val isWhole = listed?.isSuccess == true &&
                runSuspendCatching { paykitRequests.listedKeys() }.getOrNull() != null
            if (!isWhole) return
        }
        val isPayable = current?.isOver == false && !(current.isOpen && isPastExpiry(current))
        if (isPayable || reviewedRequest()?.key != request.key) return
        hideSheet()
        if (toastPaidRequest(current)) return
        toastRequestRefusal(endOf(request, current), request)
    }

    /**
     * Says why a payment's review ends, and notes a request's expiry, so that it isn't told again. [payment] tells one
     * whose screen is gone from others with the same words.
     */
    private fun toastRequestRefusal(
        refusal: PaykitRefusal,
        request: PaykitIncomingRequest?,
        payment: String? = null,
        earlierPayment: Toast.EarlierPayment? = null,
    ) {
        if (refusal == PaykitRefusal.EXPIRED && request != null) keyToldExpired = request.key
        toastPaykitRefusal(refusal, isRequest = request != null, payment, earlierPayment)
    }

    /** Says why the payment of a tapped notification doesn't open. [request] is null once it isn't listed. */
    @VisibleForTesting
    internal fun toastGoneRequest(request: PaykitIncomingRequest?) {
        if (toastPaidRequest(request)) return
        val refusal = when {
            request == null -> PaykitRefusal.UNAVAILABLE
            request.isOver -> endOf(request, request)
            // A payment may have gone out for it.
            else -> PaykitRefusal.UNDER_WAY
        }
        toastPaykitRefusal(refusal)
    }

    /** Says that the offer of a tapped notification can't be answered any more, as its review would. */
    @VisibleForTesting
    internal fun toastGoneOffer(kind: PaykitOffer.Kind) {
        val (title, description) = when (kind) {
            PaykitOffer.Kind.SUBSCRIPTION -> R.string.subscriptions__subscription to R.string.subscriptions__unavailable
            PaykitOffer.Kind.ALLOWANCE ->
                R.string.subscriptions__allowance_title to R.string.subscriptions__allowance_error_unavailable
        }
        toast(
            type = Toast.ToastType.ERROR,
            title = context.getString(title),
            description = context.getString(description),
            testTag = "OfferUnavailableToast",
        )
    }

    /** Why the review of [request], which is over and not paid, closes. [current] is null once it isn't listed. */
    private fun endOf(request: PaykitIncomingRequest, current: PaykitIncomingRequest?): PaykitRefusal {
        return when (current?.status) {
            PaykitIncomingRequest.Status.HANDLED_ELSEWHERE -> PaykitRefusal.UNDER_WAY
            PaykitIncomingRequest.Status.EXPIRED -> PaykitRefusal.EXPIRED
            // A Billing Period past its deadline is no longer listed as due.
            PaykitIncomingRequest.Status.UNAVAILABLE, PaykitIncomingRequest.Status.PAYABLE,
            PaykitIncomingRequest.Status.HELD, null,
            -> if (isPastExpiry(current ?: request)) PaykitRefusal.EXPIRED else PaykitRefusal.UNAVAILABLE
            else -> PaykitRefusal.UNAVAILABLE
        }
    }

    private fun isPastExpiry(request: PaykitIncomingRequest): Boolean =
        request.expiresAtMs?.let { it <= clock.nowMs() } == true

    private fun reviewedRequest(): PaykitIncomingRequest? =
        (currentSheet.value as? Sheet.Send)?.request?.takeUnless { isContactPaymentUnderWay }

    /** Asks where the payment goes until Paykit knows it, or closes [sheet] with the reason. */
    private suspend fun awaitDestinations(sheet: Sheet.Send, request: PaykitIncomingRequest): List<PaykitDestination>? {
        var attempt = 0
        var logged: String? = null
        while (currentSheet.value === sheet) {
            var isAnswered = true
            val refusal = runSuspendCatching { paykitRequests.destinationsOf(request) }.fold(
                onSuccess = { return it },
                onFailure = {
                    val description = PaykitWalletService.describe(it)
                    // The next tries mostly get the same answer.
                    if (description != logged) {
                        Logger.warn("Failed to read where a payment request is paid: '$description'", it, context = TAG)
                        logged = description
                    }
                    isAnswered = it !is PaykitRequestsError.NoAnswer
                    PaykitRefusal.of(paykitRequests.refusalCode(it))
                },
            )
            val isWaiting = refusal == PaykitRefusal.WAITING || refusal == PaykitRefusal.CLOCK_BEHIND
            if (!isWaiting || attempt >= PAYMENT_DETAILS_QUICK_RETRIES) {
                // The wallet, which still waits for its server, would tell it only after that.
                val current = request.takeIf { isAnswered }
                    ?.let { runSuspendCatching { paykitRequests.current(it) }.getOrNull() }
                if (currentSheet.value === sheet) {
                    hideSheet()
                    if (!toastPaidRequest(current)) {
                        // It is still open, and its details may come later.
                        val told = if (refusal == PaykitRefusal.WAITING) PaykitRefusal.REFUSED else refusal
                        toastRequestRefusal(told, request)
                    }
                }
                // The lists may still show it as one to pay.
                if (refusal == PaykitRefusal.ALREADY_PAID) paykitRequests.notifyChanged()
                return null
            }
            if (attempt == 0) toastWaitingForDetails(refusal)
            attempt++
            withTimeoutOrNull(PAYMENT_DETAILS_QUICK_RETRY) { paykitRequests.changes.first() }
        }
        return null
    }

    /** Says that [request] is already paid, or that an Allowance pays it now, and whether either is so. */
    private fun toastPaidRequest(request: PaykitIncomingRequest?): Boolean {
        val isPaid = request?.status == PaykitIncomingRequest.Status.PAID
        val isBeingPaid = request?.status == PaykitIncomingRequest.Status.BEING_PAID && request.awaitsAutomaticPayment
        when {
            isPaid -> toastPaykitRefusal(PaykitRefusal.ALREADY_PAID)

            isBeingPaid -> toast(
                type = Toast.ToastType.INFO,
                title = context.getString(R.string.subscriptions__allowance_payment_in_progress),
                testTag = "AllowancePaymentInProgressToast",
            )

            else -> return false
        }
        return true
    }

    private fun toastWaitingForDetails(refusal: PaykitRefusal) = toast(
        type = Toast.ToastType.INFO,
        title = context.getString(R.string.wallet__payment_request),
        description = context.getString(
            if (refusal == PaykitRefusal.CLOCK_BEHIND) {
                refusal.description(isRequest = true)
            } else {
                R.string.wallet__payment_request_waiting_for_details
            }
        ),
    )

    private fun toastPaykitRefusal(
        refusal: PaykitRefusal,
        isRequest: Boolean = true,
        payment: String? = null,
        earlierPayment: Toast.EarlierPayment? = null,
    ) {
        val description = context.getString(refusal.description(isRequest))
        if (refusal == PaykitRefusal.ALREADY_PAID) {
            toast(type = Toast.ToastType.INFO, title = description, testTag = refusal.testTag)
            return
        }
        toast(
            type = Toast.ToastType.ERROR,
            title = context.getString(refusal.title(isRequest)),
            description = description,
            testTag = refusal.testTag,
            replaceKey = payment,
            interruptible = payment == null,
            earlierPayment = earlierPayment,
        )
    }

    /** Fills the review with the ways of the active request's payment and opens it on the balance that pays best. */
    private suspend fun reviewPaymentRequest(sheet: Sheet.Send, walletGeneration: Long?) {
        val payment = activeContactPayment ?: return
        val route = readPaykitRoute(payment)
        requireCurrentPaymentPreparation(walletGeneration)
        if (route.isUnanswered) return closeUnanswered(sheet, payment)
        val takesUsdtOnly = route.usdtUnits != null && route.lightningSats == null && route.onchainSats == null
        if (takesUsdtOnly && !isUsdtEnabled.value) {
            requestUsdtEnable(onCancel = { if (currentSheet.value === sheet) hideSheet() }) {
                if (activeContactPayment === payment && canPrepareSend(walletGeneration)) {
                    prepareReview { reviewPaymentRequest(sheet, walletGeneration) }
                }
            }
            return
        }
        untilSparkAlonePays(payment, route, walletGeneration) { awaitRouteBalances(route, walletGeneration) }
        if (currentSheet.value !== sheet || activeContactPayment !== payment) return
        refreshUsdtBalance(route)
        requireCurrentPaymentPreparation(walletGeneration)
        untilSparkAlonePays(payment, route, walletGeneration) { awaitRunningNode(payment, route, walletGeneration) }
        if (currentSheet.value !== sheet || activeContactPayment !== payment) return
        applyPaykitRoute(payment, route)
        val step = contactPaymentStep(payment, sheet, walletGeneration) ?: return
        _sendUiState.update {
            val isAsSubscribed = step != SendRoute.Amount && payment.costsAsSubscribed(it)
            it.copy(requiresAmountReview = payment.isFirstPayment && !isAsSubscribed)
        }
        showContactPaymentStep(sheet, step, walletGeneration)
        if (_sendUiState.value.paykitUsesUsdt) return
        refreshOnchainSendIfNeeded(walletGeneration)
        estimateLightningRoutingFeesIfNeeded(walletGeneration)
    }

    /**
     * The step a payment opens on: its review, or Amount when the balance it is paid from says no. Null once it is
     * closed.
     */
    private suspend fun contactPaymentStep(
        payment: ContactPaymentContext,
        sheet: Sheet.Send,
        walletGeneration: Long?,
    ): SendRoute? {
        val spending = routeSpendingPayment()
        requireCurrentPaymentPreparation(walletGeneration)
        val isPayable = fundSavingsPayment(walletGeneration)
        if (currentSheet.value !== sheet) return null
        if (!isPayable) {
            // It may close before its sheet was visible, and would open by itself again and again.
            payment.request?.let { paymentRequestPresenter.markShown(it) }
            hideSheet()
            return null
        }
        val state = _sendUiState.value
        return when {
            state.paykitUsesUsdt -> if (state.isAmountInputValid) SendRoute.UsdtReview else SendRoute.Amount
            spending == PaykitRouteOutcome.REFUSED -> SendRoute.Amount
            else -> SendRoute.Confirm
        }
    }

    /**
     * Pays from a hardware wallet that covers the amount when Savings doesn't, or says how much is missing. False for
     * an amount too small to be paid on-chain at all, after saying so.
     */
    private suspend fun fundSavingsPayment(walletGeneration: Long?): Boolean {
        val state = _sendUiState.value
        if (state.paykitUsesUsdt || state.payMethod != SendMethod.ONCHAIN || state.isAmountInputValid) return true
        val dustLimit = Defaults.dustLimit.toULong()
        if (state.amount <= dustLimit) {
            toast(
                type = Toast.ToastType.ERROR,
                title = context.getString(R.string.wallet__lnurl_pay__error_min__title),
                description = context.getString(R.string.wallet__lnurl_pay__error_min__description)
                    .replace("{amount}", formatMoneyValue(dustLimit.safe() + 1uL.safe())),
                testTag = "PaymentRequestAmountTooLowToast",
            )
            return false
        }
        // Savings cached from the last run can predate a deposit: Confirm opens, and its swipe waits for the sync.
        if (!hasSyncedSavings()) return true
        // The published balance can lag the node's, so a refusal reads the node's first.
        walletRepo.syncBalances()
        requireCurrentPaymentPreparation(walletGeneration)
        _sendUiState.update { it.copy(isAmountInputValid = validateAmount(it.amount)) }
        if (_sendUiState.value.isAmountInputValid) return true
        if (selectHardwareFundingSourceForAmount(state.amount, walletGeneration)) return true
        val shortfall = state.amount.safe() - walletRepo.balanceState.value.maxSendOnchainSats.safe()
        toast(
            type = Toast.ToastType.ERROR,
            title = context.getString(R.string.other__pay_insufficient_savings),
            description = context.getString(R.string.other__pay_insufficient_savings_amount_description)
                .replace("{amount}", formatMoneyValue(shortfall)),
            testTag = "InsufficientSavingsToast",
        )
        return true
    }

    private suspend fun showContactPaymentStep(sheet: Sheet.Send, route: SendRoute, walletGeneration: Long?) {
        if (!canPrepareSend(walletGeneration)) return
        isContactPaymentReviewed = route != SendRoute.Amount
        _currentSheet.update { if (it === sheet) sheet.copy(route = route, isPreparing = false) else it }
    }

    /** Closes the [sheet] of a request whose only way to be paid gave no answer. It is still open. */
    private fun closeUnanswered(sheet: Sheet.Send, payment: ContactPaymentContext) {
        if (currentSheet.value !== sheet) return
        hideSheet()
        toastRequestRefusal(PaykitRefusal.CONTACT_UNCHECKED, payment.request)
    }

    /**
     * What the ways of [payment] ask. An LNURL is asked for its limits, for up to [LNURL_LIMITS_WAIT]: without an
     * answer the payment goes without it.
     */
    private suspend fun readPaykitRoute(payment: ContactPaymentContext): PaykitRouteUi {
        fun destination(rail: PaykitMethodAttempt.Rail) = payment.destinations.firstOrNull { it.rail == rail }
        val lightning = destination(PaykitMethodAttempt.Rail.LIGHTNING)
        // On a job of its own, as the call itself doesn't end with its caller.
        val decoding = lightning?.let { viewModelScope.async { runSuspendCatching { coreService.decode(it.payload) } } }
        val answer = decoding?.let { withTimeoutOrNull(LNURL_LIMITS_WAIT) { it.await() } }
        val decoded = answer?.getOrNull()
        val invoice = (decoded as? Scanner.Lightning)?.invoice
        val lnurl = (decoded as? Scanner.LnurlPay)?.let { LnurlParams.LnurlPay(it.data) }
        // A contact's invoice for one amount is paid that amount, and its LNURL at least its minimum.
        val contactSats = (invoice?.amountSatoshis ?: lnurl?.data?.minSendableSat())
            ?.takeIf { it > 0uL && payment.request == null }
        return PaykitRouteUi(
            lightningSats = contactSats ?: lightning?.sats?.takeIf { invoice != null || lnurl != null },
            requestMsats = lightning?.takeIf { payment.request != null }?.let { PaykitBitcoin.msats(it.amount) },
            onchainSats = destination(PaykitMethodAttempt.Rail.ONCHAIN)?.sats,
            usdtUnits = destination(PaykitMethodAttempt.Rail.USDT)?.usdtUnits,
            invoice = invoice,
            lnurl = lnurl,
            isUnanswered = decoding != null && answer == null && payment.destinations.all { it.rail == lightning.rail },
        )
    }

    /**
     * A request or contact can be opened before the node runs or its channels reconnect, so wait for them before
     * [route] is weighed against the balances, unless Spark covers it. What only Savings pays needs just the node.
     */
    private suspend fun awaitRouteBalances(route: PaykitRouteUi, walletGeneration: Long?) {
        if (route.lightningSats == null && route.onchainSats == null || activeHardwareWalletId != null) return
        // Before the channels are read, which finds none while the node only gets to run.
        val wasRunning = lightningRepo.lightningState.value.nodeLifecycleState.isRunning()
        // A node that just started runs before its channels are published, and those go stale once a peer drops. What
        // is paid on-chain only needs none of them.
        if (wasRunning && route.lightningSats != null) {
            lightningRepo.refreshChannelsAndPeers(onRefreshed = walletRepo::refreshMaxSendLightning)
        }
        val lightning = lightningRepo.lightningState.value
        val isReconnecting = lightning.channels.isNotEmpty() && lightning.channels.none { it.isUsable }
        val waitsForChannel = isReconnecting && needsChannel(route)
        if (wasRunning && lightning.nodeLifecycleState.isRunning() && !waitsForChannel) return
        waitForUsableChannels(walletGeneration, route.lightningSats, needsNode = true) { needsChannel(route) }
    }

    /** Whether Spending may pay [route]: its Lightning endpoint, or an on-chain one that Savings doesn't cover. */
    private fun needsChannel(route: PaykitRouteUi): Boolean = route.lightningSats != null || !savingsCover(route)

    /**
     * With no node start coming, or one that takes longer than [awaitRouteBalances] waits, a request waits for the node
     * to run, also when it stops again meanwhile: a balance no running node confirmed never tells how it is paid. Spark
     * and USDT need no node.
     */
    private suspend fun awaitRunningNode(
        payment: ContactPaymentContext,
        route: PaykitRouteUi,
        walletGeneration: Long?,
    ) {
        if (route.lightningSats == null && route.onchainSats == null || activeHardwareWalletId != null) return
        while (!lightningRepo.lightningState.value.nodeLifecycleState.isRunning()) {
            val sparkCovers = route.lightningSats?.let { lightningRepo.canSendWithSpark(it) } == true
            if (sparkCovers || paysUsdtFirst(route, payment.request?.amount?.toPaykitAmount()?.asset)) return
            lightningRepo.lightningState.first { it.nodeLifecycleState.isRunning() }
            waitForUsableChannels(walletGeneration, route.lightningSats, needsNode = true) { needsChannel(route) }
        }
    }

    /**
     * Runs a [wait] for the node, which ends once Spark alone can pay the invoice of a request, or nothing can. An
     * LNURL has no invoice yet, so for that one it ends only once nothing can. A payment without a request waits for
     * the node.
     */
    private suspend fun untilSparkAlonePays(
        payment: ContactPaymentContext,
        route: PaykitRouteUi,
        walletGeneration: Long?,
        wait: suspend () -> Unit,
    ) {
        val sats = route.lightningSats?.takeIf { route.isLightningInLimits }
        val bolt11 = route.invoice?.bolt11
        if (payment.request == null || sats == null) return wait()
        val awaitEnd: suspend () -> Unit = {
            // Spark alone can pay before the transfers are read.
            val transfers = knownTransfers.onStart { emit(null) }
            combine(lightningRepo.sparkAloneChanges, transfers) { _, known -> known }.first { known ->
                bolt11 != null && lightningRepo.canPayWithSparkAlone(sats, bolt11) || isShortWithoutNode(route, known)
            }
        }
        if (!waitUnless(awaitEnd, wait)) return
        requireCurrentPaymentPreparation(walletGeneration)
        walletRepo.refreshMaxSendLightning()
        requireCurrentPaymentPreparation(walletGeneration)
    }

    /**
     * Whether Spending doesn't cover a request that only it can pay on [route], and a running node wouldn't change
     * that. False whenever that isn't certain, as while one of [transfers] runs or, with null, while they aren't known.
     * With an address the node's sync may tell of a deposit to Savings.
     */
    private fun isShortWithoutNode(route: PaykitRouteUi, transfers: List<TransferEntity>?): Boolean {
        val sats = route.lightningSats ?: return false
        if (!isPaidFromSpendingOnly(route) || transfers?.isEmpty() != true) return false
        // Asked last, as Spark can change while the transfers are read.
        return lightningRepo.isShortWithSparkAlone(sats, route.invoice?.bolt11)
    }

    private fun isPaidFromSpendingOnly(route: PaykitRouteUi): Boolean =
        route.onchainSats == null && (route.usdtUnits == null || !isUsdtEnabled.value)

    private fun refreshUsdtBalance(route: PaykitRouteUi) {
        if (!usdtRepo.shouldRefresh(isUsdtEnabled.value) || route.usdtUnits == null) return
        viewModelScope.launch { usdtRepo.refresh(history = false) }
    }

    /**
     * Waits for the current USDT balance, where that decides: the review of bitcoin opens without it. A refresh waits
     * for one that runs, and does nothing soon after one.
     */
    private suspend fun awaitUsdtBalance(session: Long = sendSession) {
        if (usdtRepo.shouldRefresh(isUsdtEnabled.value)) whileSendLasts(session) { usdtRepo.refresh(history = false) }
    }

    /**
     * Waits for a [read] the send of [session] needs. Once that send is closed or replaced the wait ends its caller at
     * once, also when the read itself can't be stopped.
     */
    private suspend fun whileSendLasts(session: Long, read: suspend () -> Unit) {
        val walletGeneration = connectionRecovery.currentGeneration()
        val reading = viewModelScope.launch { read() }
        try {
            coroutineScope {
                val ended = launch { sendSessions.first { it != session } }
                select {
                    reading.onJoin {}
                    ended.onJoin {}
                }
                ended.cancel()
            }
        } finally {
            reading.cancel()
        }
        requireCurrentPaymentPreparation(walletGeneration)
        if (session != sendSession) throw CancellationException("Send state changed")
    }

    private fun applyPaykitEndpoints(payment: ContactPaymentContext, route: PaykitRouteUi) {
        val address = payment.destinations.firstOrNull { it.rail == PaykitMethodAttempt.Rail.ONCHAIN }?.payload
        val recipient = payment.destinations.firstOrNull { it.rail == PaykitMethodAttempt.Rail.USDT }
            ?.let { PaykitUsdtProfile.address(it.payload) }
        _sendUiState.update {
            it.copy(
                address = address.orEmpty(),
                addressInput = address.orEmpty(),
                isAddressInputValid = address != null,
                decodedInvoice = route.invoice,
                lnurl = route.lnurl,
                usdtRecipient = recipient?.takeIf { isUsdtEnabled.value },
                paykitRoute = route,
            )
        }
    }

    /**
     * Shows the ways of [payment] on the balance that pays it best: a request's price, or for a contact no amount yet
     * unless its invoice names one.
     */
    private suspend fun applyPaykitRoute(payment: ContactPaymentContext, route: PaykitRouteUi) {
        val isRequest = payment.request != null
        val asked = if (isRequest) payment.request.amount.toPaykitAmount()?.asset else PaykitAsset.BTC
        // It can wait for the USDT balance, so nothing of the payment changes before.
        val usesUsdt = prefersUsdt(route, asked)
        applyPaykitEndpoints(payment, route)
        // Its own Send pays from the hardware wallet it was opened on.
        val isHardware = _sendUiState.value.hardwareWalletId != null
        val payMethod = if (isHardware) SendMethod.ONCHAIN else preferredPayMethod(route)
        val source = if (payMethod == SendMethod.LIGHTNING) SendFundingSource.Spending else SendFundingSource.Savings
        val invoiceSats = route.invoice?.amountSatoshis?.takeIf { payMethod == SendMethod.LIGHTNING && !usesUsdt }
        _sendUiState.update {
            it.copy(
                paykitUsesUsdt = usesUsdt,
                paykitAmount = route.amount(SendFundingSource.Usdt)?.takeIf { isRequest }?.inputValue.orEmpty(),
                payMethod = payMethod,
                amount = (if (isRequest) route.amount(source)?.atomic else invoiceSats) ?: 0uL,
            )
        }
        _sendUiState.update {
            it.copy(isAmountInputValid = if (usesUsdt) validUsdtAmount(it.paykitAmount) else validateAmount(it.amount))
        }
        updateCanSwitchWallet()
    }

    /** USDT pays first what is asked in dollars or USDT, else only when no bitcoin balance can pay. */
    private suspend fun prefersUsdt(route: PaykitRouteUi, asked: PaykitAsset?): Boolean {
        if (route.usdtUnits == null || !isUsdtEnabled.value) return false
        if (route.lightningSats == null && route.onchainSats == null) {
            // The balance tells whether it can be paid at all.
            awaitUsdtBalance()
            return true
        }
        if (asked != PaykitAsset.BTC) return paysUsdtFirst(route, asked)
        // Bitcoin that arrives while the USDT balance is read still pays.
        return !canPayBitcoin(route) && coversUsdt(route) && !canPayBitcoin(route)
    }

    private suspend fun canPayBitcoin(route: PaykitRouteUi): Boolean {
        val canUseSavings = route.onchainSats != null &&
            walletRepo.balanceState.value.maxSendOnchainSats > Defaults.dustLimit.toULong()
        return canUseSavings || canPayLightning(route)
    }

    /** Whether USDT pays whatever the bitcoin balances are. */
    private suspend fun paysUsdtFirst(route: PaykitRouteUi, asked: PaykitAsset?): Boolean =
        asked != PaykitAsset.BTC && coversUsdt(route)

    private suspend fun coversUsdt(route: PaykitRouteUi): Boolean {
        val units = route.usdtUnits?.takeIf { isUsdtEnabled.value } ?: return false
        awaitUsdtBalance()
        return (usdtRepo.state.value.balance ?: 0uL) >= units
    }

    /**
     * Spending when it can pay the Lightning endpoint, else Savings when it covers the amount. A payment neither can
     * make goes to Spending, which can also reach an on-chain endpoint, unless it is empty.
     */
    private suspend fun preferredPayMethod(route: PaykitRouteUi): SendMethod {
        if (route.onchainSats == null || canPayLightning(route)) return SendMethod.LIGHTNING
        return if (savingsCover(route) || isSpendingEmpty()) SendMethod.ONCHAIN else SendMethod.LIGHTNING
    }

    private fun savingsCover(route: PaykitRouteUi): Boolean =
        route.onchainSats?.let { walletRepo.balanceState.value.maxSendOnchainSats >= it } == true

    private fun isSpendingEmpty(): Boolean =
        walletRepo.balanceState.value.maxSendLightningSats == 0uL && !lightningRepo.canWithdrawWithSpark(1uL)

    private suspend fun canPayLightning(route: PaykitRouteUi): Boolean {
        val sats = route.lightningSats?.takeIf { route.isLightningInLimits } ?: return false
        return sats <= spendingCapacitySats(sats) && lightningRepo.canSend(sats)
    }

    /** What the active payment costs each way: a request's price, or the [amount] the user pays a contact. */
    private fun SendUiState.pricedRoute(amount: ULong = this.amount): PaykitRouteUi? =
        paykitRoute?.let { if (isPaymentRequest) it else it.paying(amount) }

    /**
     * Picks how Spending pays the active payment: its Lightning endpoint when that works, else the on-chain one within
     * a quoted fee. Shows why when neither works, unless not [toastsRefusal], and leaves the amount invalid so nothing
     * can be swiped.
     */
    private suspend fun routeSpendingPayment(toastsRefusal: Boolean = true): PaykitRouteOutcome {
        val payment = activeContactPayment ?: return PaykitRouteOutcome.READY
        val state = _sendUiState.value
        val route = state.pricedRoute() ?: return PaykitRouteOutcome.READY
        if (state.payMethod != SendMethod.LIGHTNING || state.paykitUsesUsdt) return PaykitRouteOutcome.READY
        if (canPayLightning(route)) {
            _sendUiState.update {
                it.copy(
                    amount = requireNotNull(route.lightningSats),
                    isAmountInputValid = true,
                    isRefusedWithoutNode = false,
                    decodedInvoice = route.invoice,
                    lnurl = route.lnurl,
                    // An earlier on-chain quote's fee would stay on Confirm until the invoice's estimate is in.
                    lightningFeeSats = null,
                    paykitRoute = route.copy(spendingOnchain = null),
                )
            }
            return PaykitRouteOutcome.READY
        }
        val sats = route.onchainSats
        val generation = sendStateGeneration
        _sendUiState.update { it.copy(isLoading = true) }
        val quote = sats?.let {
            paykitRails.spendingOnchainQuote(
                address = state.address,
                sats = it,
                contact = payment.publicKey,
                isRequest = payment.request != null,
            )
        }
        // The quote of a payment closed, replaced or moved to another balance meanwhile never lands on the next one.
        if (generation != sendStateGeneration || activeContactPayment !== payment) return PaykitRouteOutcome.STALE
        if (_sendUiState.value.payMethod != state.payMethod || _sendUiState.value.amount != state.amount) {
            _sendUiState.update { it.copy(isLoading = false) }
            return PaykitRouteOutcome.STALE
        }
        val fee = quote as? PaykitSpendingQuote.Fee
        val isNodeRunning = lightningRepo.lightningState.value.nodeLifecycleState.isRunning()
        _sendUiState.update {
            it.copy(
                isLoading = false,
                amount = if (fee != null) requireNotNull(sats) else it.amount,
                isAmountInputValid = fee != null,
                isRefusedWithoutNode = payment.request != null && isPaidFromSpendingOnly(route) && !isNodeRunning,
                decodedInvoice = if (fee != null) null else it.decodedInvoice,
                lnurl = if (fee != null) null else it.lnurl,
                lightningFeeSats = fee?.sats?.toLong(),
                paykitRoute = route.copy(
                    spendingOnchain = fee?.let { quoted ->
                        PaykitRouteUi.SpendingOnchain(
                            feeSats = quoted.sats,
                            swapProvider = quoted.swapProvider,
                            swapProviderName = pubkyRepo.namedContacts.value.firstOrNull { contact ->
                                PubkyPublicKeyFormat.matches(contact.publicKey, quoted.swapProvider)
                            }?.name,
                        )
                    },
                ),
            )
        }
        if (fee != null) return PaykitRouteOutcome.READY
        if (toastsRefusal) toastSpendingRefusal(route, quote)
        return PaykitRouteOutcome.REFUSED
    }

    /**
     * Runs [block], which asks where the active contact payment goes and what that costs, or loads the fee rates of
     * another one, and ends it with null once the user leaves or changes the payment, or did since [resets] was read.
     * Only for what comes before a swipe.
     */
    private suspend fun <T : Any> quoteContact(resets: Long, block: suspend () -> T): T? = coroutineScope {
        if (resets != amountResets) return@coroutineScope null
        val session = sendSession
        val quote = async { block() }.also { contactQuoteJob = it }
        quote.join()
        contactQuoteJob = null
        if (!quote.isCancelled) return@coroutineScope quote.await()
        _sendUiState.update { if (it.session == session) it.copy(isLoading = false) else it }
        null
    }

    private suspend fun toastSpendingRefusal(route: PaykitRouteUi, quote: PaykitSpendingQuote?) {
        val asked = route.lightningSats ?: route.onchainSats ?: 0uL
        val isBalanceShort = quote is PaykitSpendingQuote.BalanceShort || !canSpendingCover(route, asked)
        val lnurl = route.lnurl
        if (!isBalanceShort && lnurl != null && !validateLnurlAmount(lnurl, route.requestMsats ?: satsToMsat(asked))) {
            return
        }
        val isSettling = quote is PaykitSpendingQuote.WithdrawalSettling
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
                    isSettling -> R.string.wallet__send_paykit_withdrawal_settling__description
                    else -> R.string.wallet__send_paykit_no_route__description
                }
            ),
            testTag = when {
                isBalanceShort -> "PaykitRouteBalanceToast"
                isSettling -> "PaykitRouteSettlingToast"
                else -> "PaykitRouteNoneToast"
            },
        )
    }

    private suspend fun reviewUsdtAmount(isAmountLeft: () -> Boolean) {
        if (!validUsdtAmount(_sendUiState.value.paykitAmount)) return
        activeContactPayment?.let { previewContactPayment(it, sendSession) ?: return }
        if (isAmountLeft()) return
        isContactPaymentReviewed = true
        setSendEffect(SendEffect.NavigateToUsdtReview)
    }

    /** After another balance was picked: shows how it pays, and its own review when the asset changed. */
    private suspend fun onContactPaymentSourceChanged(previous: SendUiState, resets: Long) {
        val payment = activeContactPayment ?: return
        val session = sendSession
        // The swipe waits until the review shows where the new balance pays a contact, and for what fee.
        _sendUiState.update { it.copy(isContactRouteLoading = true) }
        val isShown = quoteContact(resets) {
            val isPreviewed = !isContactPaymentReviewed || previewContactPayment(payment, session) != null
            if (isPreviewed) routeSpendingPayment()
            isPreviewed
        }
        // Another payment that took Send over meanwhile keeps its own screens.
        if (session != sendSession) return
        _sendUiState.update {
            it.copy(isContactRouteLoading = false, isAmountInputValid = isShown == true && it.isAmountInputValid)
        }
        if (isShown == null) return
        estimateLightningRoutingFeesIfNeeded()
        if (session != sendSession) return
        val current = _sendUiState.value
        if (!isContactPaymentReviewed || current.paykitUsesUsdt == previous.paykitUsesUsdt) return
        if (!current.isAmountInputValid) {
            isContactPaymentReviewed = false
            setSendEffect(SendEffect.ReturnToAmount)
            return
        }
        val route = if (current.paykitUsesUsdt) SendRoute.UsdtReview else SendRoute.Confirm
        setSendEffect(SendEffect.ShowPaykitConfirmation(route, session))
    }

    private suspend fun proceedWithContactPayment(payment: ContactPaymentContext, reviewedFee: OnchainFeeUi) {
        // One whose end isn't known yet is never handed over again.
        if (isContactPaymentUnderWay) return
        val session = sendSession
        val isRequest = payment.request != null
        val previewed = previewReviewedPayment(payment, session) ?: return
        val state = _sendUiState.value.copy(onchainFeeUi = reviewedFee)
        if (!goesAsSwiped(previewed, state)) return
        val destination = previewed.destination(state)
        if (destination == null) {
            toastPaykitRefusal(PaykitRefusal.REFUSED, isRequest)
            return offerReviewAgain()
        }
        val plan = if (state.payMethod == SendMethod.ONCHAIN) {
            // An earlier payment still open may hold the coins this one needs, so it is named before any are picked.
            if (showEarlierOnchainSend(session)) return
            savingsPlan(state, session) ?: return
        } else {
            state.paykitPlan()
        }
        if (session != sendSession) return
        if (plan == null) {
            toastPaykitRefusal(PaykitRefusal.REFUSED, isRequest)
            return offerReviewAgain()
        }
        // Another balance can have been picked while the plan was made.
        if (asksToReviewAgain(_sendUiState.value)) return
        payContact(previewed, plan, destination, session)
            .onSuccess { showContactPayment(it, previewed, state, session) }
            .onFailure {
                Logger.error("Failed to pay a contact", it, context = TAG)
                if (it is PaykitRailNotSent) {
                    return showUnpreparedContactPayment(it, session, previewed, plan.amountSats)
                }
                if (session == sendSession) {
                    isContactPaymentUnderWay = false
                    toastPaykitRefusal(PaykitRefusal.REFUSED, isRequest)
                    offerReviewAgain()
                }
            }
    }

    /**
     * [payment] as Paykit pays it now. A maximum follows its fee on the review, so its last amount may not be the one
     * Paykit was asked for. Null when that can't be paid as reviewed: ways that changed are shown for a new approval.
     */
    private suspend fun previewReviewedPayment(
        payment: ContactPaymentContext,
        session: Long,
    ): ContactPaymentContext? {
        val previewed = previewContactPayment(payment, session)
        when {
            previewed == null -> if (session == sendSession) offerReviewAgain()
            previewed.hasSameEndpoints(payment) -> return previewed
            else -> prepareReview { reviewChangedContactPayment() }
        }
        return null
    }

    /** The last swipe paid nothing, so the review takes another. */
    private fun offerReviewAgain() {
        if (_sendUiState.value.hardwareWalletId == null) setSendEffect(SendEffect.ReviewAgain)
    }

    private fun logReviewChanged() = Logger.info("Asking to swipe again on a review that changed", context = TAG)

    private fun goesAsSwiped(payment: ContactPaymentContext, state: SendUiState): Boolean {
        val (session, way) = swipedContactWay ?: return true
        val isAsSwiped = way == payment.reviewedWay(state) && !state.differsFromSwiped()
        if (session != sendSession || isAsSwiped) return true
        // Its warnings and PIN were for the way shown then, so what came in since is approved with another swipe.
        _sendUiState.update { it.copy(confirmedWarnings = persistentListOf()) }
        logReviewChanged()
        setSendEffect(SendEffect.ReviewAgain)
        return false
    }

    private suspend fun payContact(
        payment: ContactPaymentContext,
        plan: PaykitPaymentPlan,
        destination: PaykitDestination,
        session: Long,
    ): Result<PaykitPayment> = runSuspendCatching {
        // Another send can have taken the screen while this one was prepared.
        if (session == sendSession) {
            isContactPaymentUnderWay = true
            contactAttempt = null
            openedSuccess = null
        }
        // Closing the sheet never stops the payment, which then reports how it ended by itself.
        val screen = object : PaykitPaymentScreen {
            override val payAgain = this@AppViewModel.payAgain.value

            override fun isShown() = session == sendSession

            override fun onBegan(attemptId: String) {
                if (isShown()) contactAttempt = session to attemptId
            }
        }
        val pay = suspend {
            when (val request = payment.request) {
                null -> paykitRequests.payContact(payment.publicKey, plan, destination, screen)
                else -> paykitRequests.payRequest(request, plan, destination, screen)
            }
        }
        val isSentBySavings =
            plan.run { rail == PaykitMethodAttempt.Rail.ONCHAIN && !viaSpending && signedTransaction == null }
        // Paykit can take a while until Savings sends, and a code with the address isn't paid meanwhile either.
        if (isSentBySavings) lightningRepo.tellingOfOnchainSend(destination.payload) { pay() } else pay()
    }.recoverCatching { error ->
        PaykitPayment(thrownRefusal(error, payment, plan) ?: throw error, attempt = null)
    }.onSuccess { (result, attempt) ->
        if (session == sendSession) return@onSuccess noteToldEnd(result, attempt, plan.rail)
        if (result !is PaykitPayResult.Refused) return@onSuccess leaveReviewOf(payment, result)
        // Nothing else tells that one of a closed sheet was refused before it began.
        val refusal = result.refusal(payment).takeIf { attempt == null }
        if (refusal != null) {
            toastRequestRefusal(
                refusal,
                payment.request,
                payment = "send $session",
                earlierPayment = Toast.EarlierPayment(payment.publicKey, plan.amountSats.takeIf { it > 0uL }),
            )
        }
    }

    /**
     * Closes another payment to the contact of [payment] that was opened before this one ended with [result], unless
     * nothing was sent: the user asks for it again if still wanted.
     */
    private fun leaveReviewOf(payment: ContactPaymentContext, result: PaykitPayResult) {
        val rank = (result as? PaykitPayResult.Outcome)?.let { PaykitOutcomeRank.of(it.outcome) }
        if (rank == PaykitOutcomeRank.FAILED) return
        // The ID of a request names no contact, so none of these is one.
        val isOpening = PubkyPublicKeyFormat.matches(_openingContact.value, payment.id)
        val isShown = currentSheet.value is Sheet.Send &&
            PubkyPublicKeyFormat.matches(activeContactPayment?.id, payment.id)
        if (!isOpening && !isShown) return
        if (isOpening) cancelContactPaymentOpening()
        if (isShown) hideSheet()
        // One that went through is told as such.
        if (rank != PaykitOutcomeRank.PAID) toastPaykitRefusal(PaykitRefusal.EARLIER_WAITS, isRequest = false)
    }

    /**
     * Why Paykit refused a payment, when it threw that instead of answering: both end the same. Null for a reason the
     * user gets no words for, as of the connection, which keeps its own, and once the USDT transfer was begun.
     */
    private fun thrownRefusal(
        error: Throwable,
        payment: ContactPaymentContext,
        plan: PaykitPaymentPlan,
    ): PaykitPayResult? = paykitRequests.refusal(error)
        ?.takeUnless { it.refusal(payment) == PaykitRefusal.REFUSED || isUsdtTransferBegun(plan) }

    private fun isUsdtTransferBegun(plan: PaykitPaymentPlan): Boolean =
        plan.usdtQuoteId != null && usdtRepo.state.value.transfers.any { it.id == plan.usdtQuoteId }

    /** The open sheet goes on to tell how a payment on [rail] ended when [result] says so, so nothing else does. */
    private fun noteToldEnd(result: PaykitPayResult, attempt: PaykitMethodAttempt?, rail: PaykitMethodAttempt.Rail) {
        if (result is PaykitPayResult.Refused) attempt?.let { pendingPaymentRepo.showedEnd(it.attemptId, false) }
        val outcome = (result as? PaykitPayResult.Outcome)?.outcome ?: return
        val rank = PaykitOutcomeRank.of(outcome)
        // The USDT review shows how the transfer goes, not that Paykit has it as paid.
        val isTold = rank == PaykitOutcomeRank.FAILED ||
            rank == PaykitOutcomeRank.PAID && rail != PaykitMethodAttempt.Rail.USDT
        if (isTold) {
            pendingPaymentRepo.showedEnd(PaykitOutcomeRank.attemptId(outcome), rank == PaykitOutcomeRank.PAID)
        }
    }

    /**
     * Shows the earlier savings payment that is still open, as only one is sent at a time. False without one, and for
     * one that doesn't pay the [address] of a code, which Lightning pays.
     */
    private suspend fun showEarlierOnchainSend(session: Long, address: String? = null): Boolean {
        val earlier = openOnchainSend(address) ?: return false
        if (session == sendSession) {
            handleOnchainPaymentFailure(
                error = OnchainSendBlockedError(earlier),
                amount = earlier.amountSats,
                sendAttempted = false,
                session = session,
            )
        }
        return true
    }

    /** The savings payment that is still open, only one that pays [address] if given. Null also if it can't be read. */
    private suspend fun openOnchainSend(address: String?): OnchainSendAttempt? =
        runSuspendCatching { lightningRepo.currentOnchainSendAttempt() }.getOrElse {
            Logger.warn("Failed to read the earlier on-chain send", it, context = TAG)
            null
        }?.takeIf { it.blocksNextSend && (address == null || it.address.isSameAddress(address)) }

    /** Whether savings began to pay the [address] of a code, which may still go out. */
    private suspend fun isBeingPaidFromSavings(address: String): Boolean =
        lightningRepo.isPreparingOnchainSend(address) || openOnchainSend(address) != null

    /**
     * Shows the on-chain payment to the address of the code on review that may still go out, as its invoice could pay
     * the code a second time. False without one, also while that can't be told.
     */
    private suspend fun showOnchainSendOfCode(session: Long): Boolean {
        val state = _sendUiState.value
        if (state.payMethod != SendMethod.LIGHTNING || state.unifiedInvoice() == null) return false
        val isPreparing = lightningRepo.isPreparingOnchainSend(state.address)
        if (showEarlierOnchainSend(session, state.address)) return true
        if (!isPreparing) {
            withTimeoutOrNull(EARLIER_SEND_TIMEOUT) { hwWalletRepo.walletIds.first { it != null } }
            // Another send can have taken the place of this one, which then ends.
            if (session != sendSession) return true
            if (hasOpenHardwareSend(state.address) != true) return false
        }
        if (session == sendSession) {
            notifySendUnresolved()
            returnToReview()
        }
        return true
    }

    /** Shows the payment from savings that held the invoice of a code back right before it was sent. */
    private suspend fun showHeldBackCodePayment(session: Long) {
        if (isSendReplaced(session)) return notifyBlockedByEarlierSend()
        if (!showOnchainSendOfCode(session) && !isSendReplaced(session)) returnToReview()
    }

    /** Whether a payment to [address] that a hardware wallet signed may still go out: null when that can't be told. */
    private suspend fun hasOpenHardwareSend(address: String): Boolean? {
        val walletIds = hwWalletRepo.walletIds.value ?: return null
        val records = walletIds.map { hwRetainedSendRepo.record(it) }
        val isOpen = records.any { it.getOrNull()?.run { !observed && this.address.isSameAddress(address) } == true }
        return if (isOpen || records.all { it.isSuccess }) isOpen else null
    }

    /**
     * Whether the [address] of a code was paid on-chain or may still be, so QuickPay doesn't pay its invoice without a
     * review. Also when that can't be told, or not within [EARLIER_SEND_TIMEOUT].
     */
    private suspend fun mayBePaidOnchain(address: String): Boolean {
        // Left behind at the limit, as a read in the core queue can't be stopped.
        val asked = viewModelScope.async(bgDispatcher) { askPaidOnchain(address) }
        return try {
            withTimeoutOrNull(EARLIER_SEND_TIMEOUT) { asked.await() } ?: true
        } finally {
            asked.cancel()
        }
    }

    private suspend fun askPaidOnchain(address: String): Boolean = runSuspendCatching {
        lightningRepo.isPreparingOnchainSend(address) ||
            lightningRepo.currentOnchainSendAttempt()?.address.isSameAddress(address) ||
            hasOpenHardwareSend(address) != false || coreService.activity.hasSentOnchainTo(address)
    }.getOrElse {
        Logger.warn("Failed to look for an on-chain payment of a code", it, context = TAG)
        true
    }

    /**
     * How a reviewed payment from Savings is made: at the fee the user approved, from the coins it is for. A fee that
     * rose above it is shown for a new swipe instead, null then.
     */
    private suspend fun savingsPlan(state: SendUiState, session: Long): PaykitPaymentPlan? {
        val approvedSats = state.onchainFeeUi.sats?.toULong()
        val rate = lightningRepo.getFeeRateForSpeed(state.speed, state.feeRates).getOrNull()?.toUInt()
        val quote = rate?.let { savingsQuote(state, approvedSats, it) }
        if (session != sendSession) return null
        if (quote == null) {
            toast(
                type = Toast.ToastType.ERROR,
                title = context.getString(R.string.common__error),
                description = context.getString(R.string.wallet__payment_fee_quote_failed),
            )
            offerReviewAgain()
            return null
        }
        val coins = quote.coins?.toImmutableList()
        if (approvedSats != null && quote.feeSats <= approvedSats) {
            return state.copy(onchainFeeUi = state.onchainFeeUi.copy(coins = coins)).paykitPlan(rate)
        }
        updateOnchainFeeUi { it.copy(sats = quote.feeSats.toLong(), coins = coins, isLoading = false) }
        dropFeeApproval()
        return null
    }

    private suspend fun savingsQuote(
        state: SendUiState,
        approvedSats: ULong?,
        satsPerVbyte: UInt,
    ): PaykitSavingsFee.Quote? {
        // Coins the user picked are paid with as they are, and never replaced by others.
        state.selectedUtxos?.let { picked ->
            val fee = approvedSats ?: lightningRepo.calculateTotalFeeAtRate(
                address = state.address,
                amountSats = state.amount,
                satsPerVByte = satsPerVbyte.toULong(),
                utxosToSpend = picked,
            ).getOrNull()
            return fee?.let { PaykitSavingsFee.Quote(it, picked.map(SpendableUtxo::outpoint)) }
        }
        if (state.isMaxAmount && !state.isPaymentRequest) {
            return lightningRepo.estimateSendAllFee(state.address, state.speed, state.feeRates).getOrNull()
                ?.let { PaykitSavingsFee.Quote(it, coins = null) }
        }
        val reviewed = state.paykitPlan(satsPerVbyte)
            ?: return PaykitSavingsFee.quote(lightningRepo, state.amount, satsPerVbyte.toULong(), state.address)
        return PaykitSavingsFee.requote(lightningRepo, reviewed, state.address)
    }

    /** Asks for a new swipe at the fee shown now, and for its warnings again. */
    private fun dropFeeApproval() {
        _sendUiState.update {
            it.copy(
                confirmedWarnings = it.confirmedWarnings
                    .filterNot { warning ->
                        warning == SanityWarning.FEE_OVER_HALF_VALUE || warning == SanityWarning.FEE_OVER_10_USD
                    }
                    .toImmutableList(),
            )
        }
        offerReviewAgain()
        toastFeeChangedNotSent()
    }

    private suspend fun showContactPayment(
        paid: PaykitPayment,
        payment: ContactPaymentContext,
        state: SendUiState,
        session: Long,
    ) {
        val (result, attempt) = paid
        if (session != sendSession) return
        // One that may be paid already is shown as pending, like one whose end isn't known: never as not sent.
        val refusal = result.refusal(payment).takeIf { result !is PaykitPayResult.MayBePaid }
        if (refusal != null) return onContactPaymentRefused(refusal, payment, session)
        val rank = (result as? PaykitPayResult.Outcome)?.let { PaykitOutcomeRank.of(it.outcome) }
        if (rank == PaykitOutcomeRank.FAILED) return showFailedContactPayment(attempt, session)
        val (paymentId, isOnchain) = shownPayment(attempt)
        // The node can report a Lightning payment before Paykit does.
        val isSuccessOpen = openedSuccess == paymentId
        if (rank != PaykitOutcomeRank.PAID) {
            if (isSuccessOpen) {
                attempt?.let { pendingPaymentRepo.showedEnd(it.attemptId, isPaid = true) }
                return
            }
            // Only a Lightning payment, a swap's hold payment included, reports its end to the pending screen.
            val isObserved = !isOnchain && paymentId.isNotEmpty()
            if (isObserved) {
                val contact = Toast.EarlierPayment(payment.publicKey, state.amount)
                pendingPaymentRepo.track(paymentId, attempt?.attemptId, contact)
            }
            setSendEffect(
                SendEffect.NavigateToPending(
                    paymentHash = paymentId,
                    amount = state.amount.toLong(),
                    observeResolution = isObserved,
                    isOnchain = isOnchain,
                )
            )
            when {
                isObserved -> {
                    attempt?.let { pendingPaymentRepo.resolveUnseenEnd(it.attemptId) }
                    resolveSettledPendingSend(paymentId)
                }

                attempt != null && result !is PaykitPayResult.MayBePaid ->
                    followToEnd(attempt.attemptId, state.amount, session)
            }
            return
        }
        onSendSuccess(
            NewTransactionSheetDetails(
                type = if (isOnchain) NewTransactionSheetType.ONCHAIN else NewTransactionSheetType.LIGHTNING,
                direction = NewTransactionSheetDirection.SENT,
                paymentHashOrTxId = paymentId,
                sats = state.amount.toLong(),
                isLoadingDetails = isOnchain,
            ),
            allowDuplicateHash = true,
            navigate = !isSuccessOpen,
        )
        if (!isOnchain) return
        activityRepo.syncActivities()
        _successSendUiState.update { it.copy(isLoadingDetails = false) }
    }

    /** What the wallet's activity lists the payment of [attempt] by, and whether that is an on-chain transaction. */
    private fun shownPayment(attempt: PaykitMethodAttempt?): Pair<String, Boolean> {
        val send = attempt?.let { paykitRails.onchainRecord(it.attemptId) }
        val holdHash = send?.holdHash
        val paymentId = holdHash ?: attempt?.txid ?: send?.candidateTxid ?: attempt?.paymentHash.orEmpty()
        return paymentId to (holdHash == null && attempt?.rail == PaykitMethodAttempt.Rail.ONCHAIN)
    }

    /**
     * Shows how the payment of [attemptId] ended in place of its pending screen once Paykit knows, as no event of the
     * payment's own tells that screen. [walletId] names the hardware wallet that signed it.
     */
    private fun followToEnd(attemptId: String, amountSats: ULong, session: Long, walletId: String? = null) {
        if (session != sendSession) return
        pendingPaymentRepo.follow(attemptId)
        viewModelScope.launch {
            val ended = paykitRequests.endOf(attemptId) ?: return@launch
            // The pending screen can still be opening.
            isPaymentResultShown.first { it }
            if (session != sendSession) return@launch
            val isPaid = ended.state == PaykitMethodAttempt.State.PAID
            // The USDT review shows how its transfer goes, which a payment that sent nothing doesn't have.
            if (ended.rail == PaykitMethodAttempt.Rail.USDT && (isPaid || sentUsdtTransfer() != null)) return@launch
            pendingPaymentRepo.showedEnd(attemptId, isPaid)
            if (!isPaid) {
                isContactPaymentUnderWay = false
                setSendEffect(SendEffect.NavigateToError(contactPaymentFailure(ended)))
                return@launch
            }
            val (paymentId, isOnchain) = shownPayment(ended)
            onSendSuccess(
                NewTransactionSheetDetails(
                    type = if (isOnchain) NewTransactionSheetType.ONCHAIN else NewTransactionSheetType.LIGHTNING,
                    direction = NewTransactionSheetDirection.SENT,
                    paymentHashOrTxId = paymentId,
                    activityWalletId = walletId,
                    sats = amountSats.toLong(),
                ),
            )
        }
    }

    /** Nothing was sent. What can be settled on the review goes on there, anything else on the error screen. */
    private suspend fun showFailedContactPayment(attempt: PaykitMethodAttempt?, session: Long) {
        isContactPaymentUnderWay = false
        when (attempt?.failure) {
            PaykitPaymentFailure.EARLIER_SEND_OPEN -> if (showEarlierOnchainSend(session)) return
            // The prepared transaction costs more than the review showed, as with other coins than it was shown for.
            PaykitPaymentFailure.FEE_CHANGED -> if (_sendUiState.value.payMethod == SendMethod.ONCHAIN) {
                refreshOnchainSendIfNeeded { dropAutoSelectedCoins() }?.join()
                if (session == sendSession) dropFeeApproval()
                return
            }

            else -> Unit
        }
        if (session != sendSession) return
        if (attempt?.viaSpending == true && attempt.failure in SPENDING_CHANGES &&
            reviewSpendingAgain(attempt.failure, session)
        ) {
            return
        }
        setSendEffect(SendEffect.NavigateToError(contactPaymentFailure(attempt)))
    }

    private suspend fun showUnpreparedContactPayment(
        error: PaykitRailNotSent,
        session: Long,
        payment: ContactPaymentContext,
        sats: ULong,
    ) {
        val minimum = error.minimumSats?.let { formatMoneyValue(it) }
        val details = PaykitPaymentFailure.details(error.failure, context, minimumAmount = minimum)
        if (session == sendSession) {
            isContactPaymentUnderWay = false
            setSendEffect(SendEffect.NavigateToError(details))
            return
        }
        // Paykit was never told to pay, so nothing else says how a payment of a closed sheet ended.
        toast(
            type = Toast.ToastType.ERROR,
            title = context.getString(PaykitRefusal.REFUSED.title(payment.request != null)),
            description = details.message,
            earlierPayment = Toast.EarlierPayment(payment.publicKey, sats),
            testTag = "PaymentRequestFailedToast",
            replaceKey = "send $session",
            interruptible = false,
        )
    }

    /** Shows how Spending pays the payment now, for a new swipe. False when there is no way left. */
    private suspend fun reviewSpendingAgain(failure: PaykitPaymentFailure?, session: Long): Boolean {
        val outcome = routeSpendingPayment(toastsRefusal = false)
        if (session != sendSession) return true
        if (outcome == PaykitRouteOutcome.REFUSED) return false
        if (failure == PaykitPaymentFailure.FEE_CHANGED) {
            dropFeeApproval()
        } else {
            _sendUiState.update { it.copy(confirmedWarnings = persistentListOf()) }
            offerReviewAgain()
            toastPaykitRefusal(PaykitRefusal.REFUSED, isRequest = activeContactPayment?.request != null)
        }
        estimateLightningRoutingFeesIfNeeded()
        return true
    }

    // An ordinary send of the hardware wallet can have handed a server the same transaction before.
    private suspend fun isRetained(signed: HwFundingSignedTx, walletId: String?): Boolean {
        val record = hwRetainedSendRepo.record(walletId ?: return true).getOrElse { return true }
        return record?.serializedTx.equals(signed.serializedTx, ignoreCase = true)
    }

    private fun PaykitPayResult.refusal(payment: ContactPaymentContext): PaykitRefusal? = when (this) {
        is PaykitPayResult.Outcome, is PaykitPayResult.Pending -> null
        is PaykitPayResult.Refused -> PaykitRefusal.of(code, isRequest = payment.request != null)
        is PaykitPayResult.MayBePaid -> PaykitRefusal.UNDER_WAY
    }

    /** Hands the transaction a hardware wallet [signed] for the reviewed request to Paykit, which broadcasts it. */
    suspend fun payRequestWithHardware(signed: HwFundingSignedTx): HwRequestPayment {
        val session = sendSession
        val payment = activeContactPayment?.let { reviewed ->
            previewReviewedPayment(reviewed, session) ?: run {
                // The review shows other ways now, which the signed transaction doesn't pay.
                val isChanged = session == sendSession && activeContactPayment !== reviewed
                return if (isChanged) HwRequestPayment.Changed else HwRequestPayment.NotSent
            }
        }
        val state = _sendUiState.value
        val destination = payment?.destination(state)
        val txId = runCatching { SignedTransactionId.fromHex(signed.serializedTx) }.getOrNull()
        if (payment == null || destination == null || txId == null) {
            toastPaykitRefusal(PaykitRefusal.REFUSED, state.isPaymentRequest)
            return HwRequestPayment.NotSent
        }
        val plan = PaykitPaymentPlan(
            rail = PaykitMethodAttempt.Rail.ONCHAIN,
            amountSats = state.amount,
            tags = state.selectedTags,
            signedTransaction = PaykitSignedTransaction(
                txid = txId,
                bytes = signed.serializedTx,
                feeSats = signed.miningFeeSats,
                mayBeOut = isRetained(signed, state.hardwareWalletId),
            ),
        )
        val (result, attempt) = payContact(payment, plan, destination, session).getOrElse {
            Logger.error("Failed to pay a contact with a hardware wallet", it, context = TAG)
            if (session != sendSession) return HwRequestPayment.NotSent
            isContactPaymentUnderWay = false
            toastPaykitRefusal(PaykitRefusal.REFUSED, state.isPaymentRequest)
            return HwRequestPayment.NotSent
        }
        if (result is PaykitPayResult.MayBePaid) {
            // Something may have paid it already, though not this transaction, which never went out.
            showContactPayment(PaykitPayment(result, attempt), payment, state, session)
            return HwRequestPayment.Changed
        }
        result.refusal(payment)?.let {
            if (session == sendSession) onContactPaymentRefused(it, payment, session)
            return if (it == PaykitRefusal.CHANGED) HwRequestPayment.Changed else HwRequestPayment.NotSent
        }
        hardwareContactPayment = txId to payment.publicKey
        return when ((result as? PaykitPayResult.Outcome)?.let { PaykitOutcomeRank.of(it.outcome) }) {
            PaykitOutcomeRank.PAID -> HwRequestPayment.Sent(txId, isPending = false)
            PaykitOutcomeRank.FAILED -> {
                if (session == sendSession) {
                    isContactPaymentUnderWay = false
                    setSendEffect(SendEffect.NavigateToError(contactPaymentFailure(attempt)))
                }
                HwRequestPayment.Changed
            }

            else -> {
                attempt?.let { followToEnd(it.attemptId, state.amount, session, state.hardwareWalletId) }
                HwRequestPayment.Sent(txId, isPending = true)
            }
        }
    }

    private suspend fun onContactPaymentRefused(refusal: PaykitRefusal, payment: ContactPaymentContext, session: Long) {
        isContactPaymentUnderWay = false
        if (refusal == PaykitRefusal.CHANGED) {
            // The review itself shows where the payment goes now.
            prepareReview { if (readContactPaymentAgain(payment, session)) reviewChangedContactPayment() }
            return
        }
        if (refusal == PaykitRefusal.EARLIER_WAITS) {
            val hold = paykitRequests.contactHold(payment.publicKey, payAgain.value)
            if (session != sendSession) return
            if (hold == PaykitContactHold.Over) return hideSheet()
            if (isHeldBack(hold, payment.publicKey, isReviewed = true)) return offerReviewAgain()
        }
        toastRequestRefusal(refusal, payment.request)
        if (refusal.keepsReview) return offerReviewAgain()
        hideSheet()
    }

    /**
     * Reads the ways of [payment] again, private or public as the user reviewed them. Without any it says why, and a
     * request, which can't be paid any more, closes.
     */
    private suspend fun readContactPaymentAgain(payment: ContactPaymentContext, session: Long): Boolean {
        val request = payment.request
        if (request == null) {
            previewContactPayment(payment, session, again = true) ?: run {
                if (session == sendSession) setSendEffect(SendEffect.ReviewAgain)
                return false
            }
        } else {
            _sendUiState.update { it.copy(isLoading = true) }
            val destinations = runSuspendCatching { paykitRequests.destinationsOf(request) }.getOrElse {
                val description = PaykitWalletService.describe(it)
                Logger.warn("Failed to read where a payment request is paid now: '$description'", it, context = TAG)
                if (session == sendSession) {
                    hideSheet()
                    toastRequestRefusal(PaykitRefusal.of(paykitRequests.refusalCode(it)), request)
                }
                return false
            }
            if (session != sendSession || activeContactPayment !== payment) return false
            val changed = payment.copy(destinations = destinations)
            activeContactPayment = changed
            _sendUiState.update { it.copy(requestWarnings = changed.warnings.toImmutableList()) }
        }
        isContactPaymentUnderWay = false
        _sendUiState.update {
            it.copy(isLoading = false, confirmedWarnings = persistentListOf(), selectedUtxos = null)
        }
        return true
    }

    /** Shows what the payment is now for a new approval. [wasLeft] says that its review isn't on screen any more. */
    private suspend fun reviewChangedContactPayment(wasLeft: Boolean = false) {
        val sheet = currentSheet.value as? Sheet.Send ?: return
        val payment = activeContactPayment ?: return
        val paidUsdt = _sendUiState.value.paykitUsesUsdt
        val step = if (payment.request != null) {
            val route = readPaykitRoute(payment)
            if (route.isUnanswered) return closeUnanswered(sheet, payment)
            applyPaykitRoute(payment, route)
            if (currentSheet.value !== sheet) return
            contactPaymentStep(payment, sheet, connectionRecovery.currentGeneration()) ?: return
        } else {
            changedContactStep(payment)
        }
        if (currentSheet.value !== sheet) return
        val isReviewChanged = wasLeft || _sendUiState.value.paykitUsesUsdt != paidUsdt
        when {
            step == SendRoute.Amount -> {
                isContactPaymentReviewed = false
                setSendEffect(SendEffect.ReturnToAmount)
            }

            isReviewChanged -> setSendEffect(SendEffect.ShowPaykitConfirmation(step, sendSession))
            step == SendRoute.Confirm -> {
                logReviewChanged()
                setSendEffect(SendEffect.ReviewAgain)
            }
        }
        refreshOnchainSendIfNeeded()
        estimateLightningRoutingFeesIfNeeded()
    }

    /** Keeps what the user entered and the balance it is paid from, while the contact still takes it that way. */
    private suspend fun changedContactStep(payment: ContactPaymentContext): SendRoute {
        _sendUiState.update {
            it.copy(
                isAmountInputValid = if (it.paykitUsesUsdt) {
                    validUsdtAmount(it.paykitAmount)
                } else {
                    validateAmount(it.amount)
                },
            )
        }
        updateCanSwitchWallet()
        val spending = routeSpendingPayment()
        val state = _sendUiState.value
        return when {
            payment.destination(state) == null || !state.isAmountInputValid -> SendRoute.Amount
            state.paykitUsesUsdt -> SendRoute.UsdtReview
            spending == PaykitRouteOutcome.READY -> SendRoute.Confirm
            else -> SendRoute.Amount
        }
    }

    private fun contactPaymentFailure(attempt: PaykitMethodAttempt?): SendFailureDetails =
        PaykitPaymentFailure.details(attempt?.failure, context, paymentRequest = attempt?.bolt11)

    /** Sends the reviewed [quote] to the payee; returns once the transfer is out and throws when nothing went out. */
    suspend fun sendPaykitUsdt(quote: UsdtQuote) {
        // The payment goes on when another send takes the place of the review that waits for it.
        viewModelScope.async { submitPaykitUsdt(quote) }.await()
    }

    private suspend fun submitPaykitUsdt(quote: UsdtQuote) {
        val session = sendSession
        val payment = activeContactPayment?.takeIf { paymentSubmission.get() == null }
        val destination = payment?.destination(_sendUiState.value)
        val units = destination?.usdtUnits
        if (payment == null || units == null || quote.amount != units) {
            throw PaykitPaymentRefusedError(PaykitRefusal.REFUSED.description(_sendUiState.value.isPaymentRequest))
        }
        val plan = PaykitPaymentPlan(
            rail = PaykitMethodAttempt.Rail.USDT,
            usdtUnits = units,
            usdtFeeCap = quote.maximumFee,
            usdtQuoteId = quote.id,
        )
        val submission = PaymentSubmission(endsWithSend = false).also(paymentSubmission::set)
        val finishSubmission = beginPaymentSubmission()
        try {
            val (result, attempt) = payContact(payment, plan, destination, session).getOrElse {
                // The review of a transfer that was begun stays, also once its request is over.
                if (session == sendSession) isContactPaymentUnderWay = isUsdtTransferBegun(plan)
                throw it
            }
            val refusal = result.refusal(payment)
            when {
                refusal == null -> Unit

                // Shown as for the other ways to pay: the review neither calls it submitted nor offers it again.
                refusal.endsUsdtReview(isRequest = payment.request != null) -> {
                    // USDT has no amount in bitcoin.
                    val state = _sendUiState.value.copy(amount = 0uL)
                    showContactPayment(PaykitPayment(result, attempt = null), payment, state, session)
                    throw usdtReviewEnd(refusal, payment, session)
                }

                else -> {
                    if (session == sendSession) isContactPaymentUnderWay = false
                    // The review says so itself, without the toast that has the wallet asked elsewhere.
                    if (refusal == PaykitRefusal.PAUSED) paykitWalletService.onPauseTold()
                    throw PaykitPaymentRefusedError(refusal.description(isRequest = payment.request != null))
                }
            }
            val rank = (result as? PaykitPayResult.Outcome)?.let { PaykitOutcomeRank.of(it.outcome) }
            if (rank == PaykitOutcomeRank.FAILED) {
                if (session == sendSession) isContactPaymentUnderWay = false
                throw PaykitPaymentRefusedError(
                    attempt?.failure?.description ?: R.string.wallet__payment_request_failed
                )
            }
            if (attempt != null && session == sendSession) {
                usdtPayment = attempt.attemptId to quote.id
                followToEnd(attempt.attemptId, _sendUiState.value.amount, session)
            }
        } finally {
            finishSubmission()
            paymentSubmission.compareAndSet(submission, null)
        }
    }

    /** Tells the USDT review of [payment], once Send acted on its [refusal], whether to ask for a new quote. */
    private fun usdtReviewEnd(refusal: PaykitRefusal, payment: ContactPaymentContext, session: Long): AppError {
        val isReviewed = session == sendSession && isContactPaymentReviewed && _sendUiState.value.paykitUsesUsdt
        if (refusal == PaykitRefusal.EARLIER_WAITS) return PaykitPaymentChangedError(leavesReview = !isReviewed)
        if (refusal != PaykitRefusal.CHANGED) return PaykitPaymentChangedError(leavesReview = true)
        // Where it goes now couldn't be read, so another quote would be for where it went before.
        if (activeContactPayment === payment) {
            return PaykitPaymentRefusedError(refusal.description(isRequest = payment.request != null))
        }
        return PaykitPaymentChangedError(leavesReview = !isReviewed)
    }

    // endregion

    // region Allowances

    private fun observeAllowances() {
        viewModelScope.launch {
            // Each waits by itself until it can be told. One that still waits as the screen closes is the next one's.
            automaticPayments.events.collect { notice ->
                var isTold = false
                launch { handlePaykitAllowanceEvent(notice) { isTold = true } }.invokeOnCompletion { cause ->
                    if (cause is CancellationException && !isTold) automaticPayments.tellLater(notice)
                }
            }
        }
        viewModelScope.launch {
            // A closed wallet has none, and lists them again once it opens.
            walletAllowances.offersToAnnounce.collectLatest {
                val signIn = paykitWalletService.currentSignIn ?: return@collectLatest
                // Those still left now: the ones shown when the list changed are marked by the time this runs.
                val offers = walletAllowances.offersToAnnounce.value
                if (offers.isNotEmpty()) announceAcceptedAllowanceOffers(offers, signIn)
            }
        }
    }

    private suspend fun handlePaykitAllowanceEvent(notice: PaykitAllowanceNotice, onTold: () -> Unit) {
        when (val event = notice.event) {
            is PaykitAllowanceEvent.PaidAutomatically -> {
                notifyAllowanceEvent(
                    signIn = notice.signIn,
                    type = Toast.ToastType.LIGHTNING,
                    title = context.getString(R.string.subscriptions__allowance_executed_title),
                    description = context.getString(R.string.subscriptions__allowance_executed_description)
                        .replace("{amount}", allowanceFiatAmount(event.amountSats))
                        .replace("{name}", allowanceContactName(event.counterparty)),
                    testTag = ALLOWANCE_PAID_TOAST,
                    // Another payment can have the same words.
                    replaceKey = event.attemptId,
                ) {
                    onTold()
                    automaticPayments.onPaidTold(event.attemptId)
                }
            }

            is PaykitAllowanceEvent.LimitReached -> {
                // Unlocked in the foreground, the request sheet already shows the request. Another activity has none.
                if (App.currentActivity?.value is MainActivity && _isAuthenticated.value) return
                notifyAllowanceEvent(
                    signIn = notice.signIn,
                    type = Toast.ToastType.WARNING,
                    title = context.getString(R.string.subscriptions__allowance_limit_title),
                    description = context.getString(R.string.subscriptions__allowance_limit_description)
                        .replace("{amount}", allowanceFiatAmount(event.amountSats))
                        .replace("{name}", allowanceContactName(event.counterparty)),
                    testTag = ALLOWANCE_LIMIT_TOAST,
                    // So can another request.
                    replaceKey = UUID.randomUUID().toString(),
                    onTold = onTold,
                )
            }
        }
    }

    private suspend fun announceAcceptedAllowanceOffers(offers: List<PaykitAllowance>, signIn: Long) {
        // Several offers accepted in one pass are announced together.
        val description = allowanceOffersAcceptedDescription(
            names = offers.map { it.counterparty }.distinct().map(::allowanceContactName),
            single = context.getString(R.string.subscriptions__allowance_offer_accepted_description),
            several = context.getString(R.string.subscriptions__allowance_offers_accepted_description),
            formatNames = { ListFormatter.getInstance().format(it) },
        ) ?: return
        notifyAllowanceEvent(
            signIn = signIn,
            type = Toast.ToastType.SUCCESS,
            title = context.getString(R.string.subscriptions__allowance_offer_accepted_title),
            description = description,
            testTag = ALLOWANCE_OFFER_TOAST,
            // Another one of the same contact has the same words.
            replaceKey = offers.joinToString { it.id },
        ) { withContext(bgDispatcher) { walletAllowances.markOffersAnnounced(offers) } }
    }

    /**
     * Posts a system notification when allowed: the request sheet that opens right after a limit is reached would cover
     * a toast. When notifications are off it falls back to one, which waits until the app is unlocked and in front, and
     * for those before it. Nothing is told once the sign-in [signIn] ended. [onTold] runs once the user was told, and
     * to its end, also when the screen closes meanwhile.
     */
    private suspend fun notifyAllowanceEvent(
        signIn: Long,
        type: Toast.ToastType,
        title: String,
        description: String,
        testTag: String,
        replaceKey: String? = null,
        onTold: suspend () -> Unit,
    ) {
        val isPosted = NotificationManagerCompat.from(context).areNotificationsEnabled() &&
            paykitNotifications.post(title, description) { paykitWalletService.currentSignIn == signIn }
        if (isPosted) return withContext(NonCancellable) { onTold() }
        val toast = Toast(
            type = type,
            title = title,
            description = description,
            autoHide = true,
            testTag = testTag,
            interruptible = false,
            replaceKey = replaceKey,
            waitsForUnlock = true,
        )
        merge(showOnceReadable(toast, signIn, onTold), paykitWalletService.signedIn.filter { it != signIn }).first()
    }

    // Emits once [toast] was on screen and [onTold] ran. While nothing can show it, as when the app is locked or not in
    // front, or once the sign-in [signIn] ended, it isn't even queued.
    @OptIn(ExperimentalCoroutinesApi::class)
    private fun showOnceReadable(toast: Toast, signIn: Long, onTold: suspend () -> Unit): Flow<Unit> {
        var isTold = false
        return combine(
            isAuthenticated,
            App.currentActivity?.showsToasts ?: flowOf(false),
            isSplashVisible,
            areToastsDisabled,
        ) { isUnlocked, isInFront, isSplashVisible, areDisabled ->
            isUnlocked && isInFront && !isSplashVisible && !areDisabled
        }.transformLatest { canRead ->
            if (canRead && !isTold && paykitWalletService.currentSignIn == signIn) {
                // It can have shown just as the last try was cut short.
                shownToast.update { shown -> shown.takeUnless { it == toast } }
                showQueued(toast, shownToast)
                isTold = true
                withContext(NonCancellable) { onTold() }
            }
            if (isTold) emit(Unit)
        }
    }

    private fun allowanceFiatAmount(sats: ULong): String =
        currencyRepo.convertSatsToFiat(sats.toLong()).getOrNull()?.let { "${it.symbol}${it.formatted}" }
            ?: "$sats sats"

    private fun allowanceContactName(publicKey: String): String =
        pubkyRepo.namedContacts.value.firstOrNull { PubkyPublicKeyFormat.matches(it.publicKey, publicKey) }
            ?.name
            ?.takeIf { it.isNotBlank() }
            ?: PubkyPublicKeyFormat.display(publicKey)

    // endregion

    /** Whether a drawer or an overlay sheet covers the screen, which holds the next payment request back. */
    fun setPaymentRequestOverlayVisible(isVisible: Boolean) {
        if (isPaymentRequestOverlayVisible == isVisible) return
        isPaymentRequestOverlayVisible = isVisible
        if (!isVisible) viewModelScope.launch { presentNextPaymentRequest() }
    }

    /**
     * Whether the user has a profile deletion open, which holds the next payment request, subscription proposal or
     * Allowance offer back.
     */
    fun setProfileDeletionOpen(isOpen: Boolean) {
        if (isProfileDeletionOpen == isOpen) return
        isProfileDeletionOpen = isOpen
        if (!isOpen) viewModelScope.launch { presentNextPaymentRequest() }
    }

    private fun canPresentPaymentRequest() = isAppOnScreen() && canShowTimedSheet() &&
        !isPaymentRequestOverlayVisible && !isProfileDeletionOpen && sheetsSlidingOut.get() == 0

    private fun isAppOnScreen(): Boolean = App.currentActivity?.hasStartedActivity == true

    // endregion

    private suspend fun showPubkyAuthWaitToastIfRestoring(walletGeneration: Long?): Boolean {
        if (pubkyRepo.publicKey.value != null) return true
        val isRestoring = isPaykitUiEnabledFromSettings() && walletRepo.walletExists() &&
            runSuspendCatching { pubkyRepo.hasIdentity() }.getOrDefault(false)
        // A wallet changed meanwhile gets no wait toast, and its link no wait.
        return actIfCurrent(walletGeneration) { if (isRestoring) showPubkyAuthWaitToast() }
    }

    private fun showPubkyAuthWaitToast() {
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

    private fun deferLockedScan(
        scan: DeferredScan,
        restoredSignIn: PubkySignIn?,
        lockedSince: Long? = null,
    ): Boolean {
        if (_isAuthenticated.value && (lockedSince == null || lockedSince == lockGeneration)) return false

        synchronized(deferredScanLock) {
            if (deferredScan == null || (scan.isPubkyAuth && deferredScan?.isPubkyAuth == false)) {
                enqueueDeferredScan(scan.copy(linkSignIn = restoredSignIn ?: scan.linkSignIn))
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

    private fun scanLogId(data: String): String {
        val scanLogInput = data.removeLightningSchemes().sanitizedQrLogValue()
        return if (scanLogInput.length > SCAN_LOG_ID_MAX_LENGTH) {
            "${scanLogInput.take(SCAN_LOG_ID_AFFIX_LENGTH)}…${scanLogInput.takeLast(SCAN_LOG_ID_AFFIX_LENGTH)}"
        } else {
            scanLogInput
        }
    }

    private fun enqueueDeferredScan(scan: DeferredScan) {
        val scanId = scanLogId(scan.data)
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
                        "'${scanLogId(queued.data)}'",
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
        Logger.info("Skipping duplicate queued scan from '${scan.source.label}': '$scanId'", context = TAG)
        if (!opensContact() || !scan.opensContact()) return copy(suppressQuickPay = suppressQuickPay)
        // The newer one decides when the contact may open: a link only under its sign-in, a scan under any.
        return copy(
            source = scan.source,
            suppressQuickPay = suppressQuickPay,
            receiptAtStart = scan.receiptAtStart,
            linkSignIn = scan.linkSignIn,
            // The higher count is the newer tap's, also where an older scan that had to wait is queued again.
            timesAppWasLeft = maxOf(timesAppWasLeft, scan.timesAppWasLeft),
        )
    }

    private fun hasDeferredScan() = synchronized(deferredScanLock) {
        deferredScan != null || scanAfterPubkyAuth != null
    }

    private fun dropDeferredScans() {
        val dropped = synchronized(deferredScanLock) {
            listOfNotNull(deferredScan, scanAfterPubkyAuth).also {
                deferredScan = null
                scanAfterPubkyAuth = null
            }
        }
        dropped.forEach { it.admission.cancel() }
    }

    private fun isScanPendingOrActive(): Boolean {
        if (scheduledScan?.job?.isActive == true) return true
        return hasDeferredScan()
    }

    private fun flushDeferredScan() {
        if (!_isAuthenticated.value) return
        if (scheduledScan?.job?.isActive == true) return
        if (sheetTransitionJob?.isActive == true) return
        if (_currentSheet.value != null) return

        val pending = synchronized(deferredScanLock) {
            deferredScan?.also { deferredScan = null } ?: scanAfterPubkyAuth.also { scanAfterPubkyAuth = null }
        } ?: return

        launchScan(
            source = pending.source,
            data = pending.data,
            startDelay = pending.startDelay,
            routePubkyKeys = pending.routePubkyKeys,
            preserveUntilComplete = true,
            allowPubkyAuth = pending.allowPubkyAuth,
            suppressQuickPay = pending.suppressQuickPay,
            walletGeneration = pending.walletGeneration,
            receiptAdmission = pending.admission,
            receiptAtStart = pending.receiptAtStart,
            linkSignIn = pending.linkSignIn,
            timesAppWasLeft = pending.timesAppWasLeft,
        )
    }

    private fun recipientReadBlocked() = hasLeftSendRecipient || _contactScan.value != null

    private fun onAddressContinue(event: SendEvent.AddressContinue) {
        val (data, suppressQuickPay, isNearbyRead) = event
        if (event.isRecipientRead && recipientReadBlocked()) {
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
        _sendUiState.update { it.copy(paykitAmount = value, isAmountInputValid = validUsdtAmount(value)) }
    }

    private fun validUsdtAmount(value: String): Boolean = runCatching {
        PaykitAmount.parseInput(PaykitAsset.USDT, value).atomic <= (usdtRepo.state.value.balance ?: 0u)
    }.getOrDefault(false)

    private suspend fun onAmountChange(amount: ULong) {
        if (_sendUiState.value.paykitUsesUsdt || !_sendUiState.value.isAmountEditable) return
        _sendUiState.update {
            it.copy(
                amount = amount,
                isAmountInputValid = validateAmount(amount),
                isMaxAmount = it.isMaxAmount && amount == it.amount,
                isHardwareMax = it.isHardwareMax && amount == it.amount,
                confirmedWarnings = persistentListOf(),
                // Another amount needs a quote of its own.
                paykitRoute = if (amount == it.amount) it.paykitRoute else it.paykitRoute?.copy(spendingOnchain = null),
            )
        }
        updateCanSwitchWallet()
    }

    private suspend fun onAmountMax(amount: ULong) {
        onAmountChange(amount)
        _sendUiState.update {
            val isWalletOnchain = it.payMethod == SendMethod.ONCHAIN && it.hardwareWalletId == null
            it.copy(
                isMaxAmount = isWalletOnchain && it.amount == amount,
                isHardwareMax = it.hardwareWalletId != null && it.amount == amount,
            )
        }
    }

    private fun onCommentChange(event: SendEvent.CommentChange) = _sendUiState.update {
        if (it.session == event.session) it.copy(comment = it.limitComment(event.value)) else it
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
            // A speed picked for a Lightning payment moves it to Savings.
            val state = if (it.payMethod == SendMethod.LIGHTNING) it.movedToSavings() else it
            state.copy(speed = speed, onchainFeeUi = it.onchainFeeUi.copy(isLoading = true))
        }
        updateCanSwitchWallet()
        setSendEffect(SendEffect.PopBack(SendRoute.Confirm))
        val generation = sendStateGeneration
        val walletGeneration = connectionRecovery.currentGeneration()
        refreshOnchainSendIfNeeded(walletGeneration) {
            val shouldResetUtxos = when (settingsStore.data.first().coinSelectAuto) {
                true -> {
                    // Not the rates of the earlier state, which may still have been loading.
                    val feeRates = _sendUiState.value.feeRates
                    val currentSatsPerVByte = feeRates?.getSatsPerVByteFor(previous.speed)
                    val newSatsPerVByte = feeRates?.getSatsPerVByteFor(speed)
                    currentSatsPerVByte != newSatsPerVByte
                }

                else -> false
            }
            val hardwareAvailableSats = previous.hardwareWalletId?.let { walletId ->
                hardwareMaxSpendable(walletId, previous.address, speed, walletGeneration)
            } ?: previous.hardwareAvailableSats
            requireCurrentPaymentPreparation(walletGeneration)
            if (generation != sendStateGeneration) return@refreshOnchainSendIfNeeded
            _sendUiState.update {
                it.copy(
                    amount = if (previous.paysHardwareMax) hardwareAvailableSats else it.amount,
                    hardwareAvailableSats = hardwareAvailableSats,
                    selectedUtxos = if (shouldResetUtxos) null else it.selectedUtxos,
                )
            }
            updateCanSwitchWallet()
        }
    }

    /** A Lightning payment as the address of its code is paid, which can ask for another amount than the invoice. */
    private fun SendUiState.movedToSavings(): SendUiState {
        val maxSendable = walletRepo.balanceState.value.maxSendOnchainSats
        return leavingSpending().copy(
            payMethod = SendMethod.ONCHAIN,
            initialSubscriptionPaymentNeedsConfirmation = initialSubscriptionPaymentNeedsConfirmation ||
                isInitialSubscriptionPayment,
            amount = onchainAmount,
            isMaxAmount = isMaxAmount && onchainAmount == amount,
            // The cached max stands in until the refresh prices this recipient and speed, or when it can't.
            isAmountInputValid = onchainAmount > Defaults.dustLimit.toULong() && onchainAmount <= maxSendable,
            confirmedWarnings = persistentListOf(),
        )
    }

    private fun updateCanSwitchWallet() {
        dropExpiredInvoice()
        val state = _sendUiState.value
        val canSwitchWallet = if (state.hardwareWalletId != null || !state.isUnified) {
            false
        } else {
            val lightningAmount = lightningAmount(state)
            val balance = walletRepo.balanceState.value
            state.onchainAmount > Defaults.dustLimit.toULong() && lightningAmount > 0uL &&
                state.onchainAmount <= balance.maxSendOnchainSats &&
                lightningAmount <= balance.maxSendLightningSats
        }
        _sendUiState.update {
            it.copy(
                canSwitchWallet = canSwitchWallet,
                canSwitchFundingSource = availableFundingSources(state).size > 1,
                fundingOptions = fundingOptions(state),
            )
        }
    }

    /**
     * Loads what the balance [requested] needs before the payment switches to it: the current USDT balance, or the fee
     * rates of this send. False when there is nothing to load. It runs beside the other send events, so nothing the
     * user does meanwhile waits behind it, and ends with the screen it was picked on: the balance picked before stays
     * then.
     */
    private fun waitForFundingSource(requested: SendFundingSource?): Boolean {
        val state = _sendUiState.value
        if (state.isRetainedHardwarePayment || keepsFundingSource()) return false
        val source = nextFundingSource(state, requested) ?: return false
        val isLoaded = when (source) {
            SendFundingSource.Spending -> true
            SendFundingSource.Usdt -> !usdtRepo.shouldRefresh(isUsdtEnabled.value)
            SendFundingSource.Savings, is SendFundingSource.Hardware -> state.feeRates != null
        }
        if (isLoaded) return false
        _sendUiState.update {
            if (it.session != state.session) return@update it
            it.copy(
                isFundingSourceLoading = true,
                // A first payment never goes out by itself from the balance the user is leaving.
                initialSubscriptionPaymentNeedsConfirmation = it.isInitialSubscriptionPayment,
            )
        }
        val wait = viewModelScope.launch(start = CoroutineStart.LAZY) {
            if (source == SendFundingSource.Usdt) awaitUsdtBalance(state.session) else loadFeeRates(state.session)
            val ready = SendEvent.FundingSourceReady(source, currentCoroutineContext().job)
            sendEvents.emit(QueuedSendEvent(ready, state.session, sendVisit, sendScreen))
        }
        fundingSourceWait = FundingSourceWait(source, state.session, wait)
        wait.invokeOnCompletion { cause ->
            if (cause != null && fundingSourceWait?.job === wait) endFundingSourceWait()
        }
        wait.start()
        return true
    }

    private suspend fun onFundingSourceReady(event: SendEvent.FundingSourceReady) {
        if (fundingSourceWait?.job !== event.wait) return
        fundingSourceWait = null
        onPaymentMethodSwitch(event.source)
    }

    /**
     * Send shows another screen, so what was picked on the one before and still loads ends: a switch, or opening the
     * fee picker, whose fees go on loading.
     */
    fun endFundingSourceWait() {
        sendScreen++
        speedAndFeeJob?.cancel()
        val wait = fundingSourceWait ?: return
        fundingSourceWait = null
        wait.job.cancel()
        endFundingSourceSwitch(wait.session)
    }

    private fun endFundingSourceSwitch(session: Long) {
        if (fundingSourceSwitch == session) fundingSourceSwitch = null
        _sendUiState.update { if (it.session == session) it.copy(isFundingSourceLoading = false) else it }
    }

    private suspend fun onPaymentMethodSwitch(requested: SendFundingSource?) {
        val session = sendSession
        try {
            switchFundingSource(requested)
        } finally {
            endFundingSourceSwitch(session)
        }
    }

    private suspend fun switchFundingSource(requested: SendFundingSource?) {
        val resets = amountResets
        if (dropExpiredInvoice()) updateCanSwitchWallet()
        val current = _sendUiState.value
        if (current.isRetainedHardwarePayment || keepsFundingSource()) return
        val nextSource = nextFundingSource(current, requested) ?: return
        if (nextSource != SendFundingSource.Spending && staysOnLightning()) return
        val target = if (nextSource == SendFundingSource.Usdt) PaykitAsset.USDT else PaykitAsset.BTC
        val converted = try {
            paymentAmountForSource(current, nextSource)
        } catch (_: PaykitAmountError.RateUnavailable) {
            return stayOnFundingSource(isRateUnavailable = true)
        } catch (_: PaykitAmountError) {
            return stayOnFundingSource(isRateUnavailable = false)
        }
        val generation = ++sendStateGeneration
        cancelOnchainSendRefresh()
        _sendUiState.update {
            val nextAmount = if (target == PaykitAsset.BTC) converted?.atomic ?: 0u else it.amount
            val state =
                if (nextSource == SendFundingSource.Spending) it.copy(spendingAmount = null) else it.leavingSpending()
            state.copy(
                isFundingSourceLoading = nextSource is SendFundingSource.Hardware,
                // Nothing prices Savings anymore once the payment leaves it.
                onchainFeeUi = it.onchainFeeUi.copy(
                    isLoading = it.onchainFeeUi.isLoading &&
                        nextSource != SendFundingSource.Spending && nextSource != SendFundingSource.Usdt,
                ),
                initialSubscriptionPaymentNeedsConfirmation = it.isInitialSubscriptionPayment,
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
        onContactPaymentSourceChanged(current, resets)
    }

    /**
     * Whether a unified code keeps being paid over Lightning, as its invoice may have been sent before: Savings and
     * hardware wallets could pay the code a second time. Once it is known as sent they are no longer offered, and its
     * swipe shows the earlier payment. While that can't be told they stay, so the next tap asks again. Also true when
     * Send went on to another payment meanwhile.
     */
    private suspend fun staysOnLightning(): Boolean {
        val state = _sendUiState.value
        val invoice = state.unifiedInvoice()?.takeIf { state.payMethod == SendMethod.LIGHTNING }
        val wasSentBefore = if (invoice != null) invoice.wasSentBefore() else false
        if (state.session != sendSession) return true
        if (wasSentBefore == true) {
            _sendUiState.update { if (it.session == state.session) it.copy(address = "", isUnified = false) else it }
            updateCanSwitchWallet()
        }
        return wasSentBefore != false
    }

    /** The invoice of a scanned code that has an address, too. */
    private fun SendUiState.unifiedInvoice() =
        decodedInvoice?.takeIf { activeContactPayment == null && address.isNotEmpty() }

    /** Drops an expired invoice as its code is paid to the address instead, which it is once known as not sent. */
    private fun SendUiState.withoutExpiredInvoice() =
        if (unifiedInvoice()?.hasExpiredByNow() == true) copy(decodedInvoice = null, isUnified = false) else this

    /**
     * Drops the invoice of a code that another balance pays once it expired, so Spending is neither offered nor taken
     * for it again. Tells whether it did.
     */
    private fun dropExpiredInvoice(): Boolean {
        val state = _sendUiState.value
        if (state.payMethod == SendMethod.LIGHTNING || state.unifiedInvoice()?.hasExpiredByNow() != true) return false
        _sendUiState.update { if (it.session == state.session) it.withoutExpiredInvoice() else it }
        return true
    }

    /** Keeps what Spending pays for when it is picked again, as the address asks for an amount of its own. */
    private fun SendUiState.leavingSpending(): SendUiState {
        val isLeft = payMethod == SendMethod.LIGHTNING && fixedOnchainAmount != null
        return withoutExpiredInvoice().copy(spendingAmount = if (isLeft) amount else spendingAmount)
    }

    /** The amount can't be converted, so the payment stays on its source, whose fee may still have been loading. */
    private fun stayOnFundingSource(isRateUnavailable: Boolean) {
        ++sendStateGeneration
        cancelOnchainSendRefresh()
        _sendUiState.update { it.copy(paykitRateUnavailable = isRateUnavailable) }
        if (_sendUiState.value.onchainFeeUi.isLoading) refreshOnchainSendIfNeeded()
    }

    private fun nextFundingSource(current: SendUiState, requested: SendFundingSource?): SendFundingSource? {
        val includesUsdt = requested != null || current.isPaymentRequest
        val sources = availableFundingSources(current).filter { includesUsdt || it != SendFundingSource.Usdt }
        if (sources.isEmpty() || requested != null && requested !in sources) return null
        val selected = current.selectedFundingSource()
        return (requested ?: sources.nextAfter(selected)).takeUnless { it == selected }
    }

    private fun paymentAmountForSource(current: SendUiState, source: SendFundingSource): PaykitAmount? {
        // A request costs what Paykit says it costs that way, never a conversion of the app's own.
        if (current.isPaymentRequest) current.paykitRoute?.let { return it.amount(source) }
        val target = if (source == SendFundingSource.Usdt) PaykitAsset.USDT else PaykitAsset.BTC
        if (source == SendFundingSource.Spending) {
            (fixedContactLightningAmount(current) ?: current.spendingAmount)?.let {
                return PaykitAmount(PaykitAsset.BTC, it)
            }
        } else if (source != SendFundingSource.Usdt) {
            // An amount typed on Spending must not replace the payee's on-chain amount.
            current.fixedOnchainAmount?.let { return PaykitAmount(PaykitAsset.BTC, it) }
        }
        val input = if (current.paykitUsesUsdt) {
            runCatching { PaykitAmount.parseInput(PaykitAsset.USDT, current.paykitAmount) }.getOrNull()
        } else {
            PaykitAmount(PaykitAsset.BTC, current.amount)
        }
        return paykitAmountConversion.convert(input, target, currencyRepo.currencyState.value.paykitRate, nowMillis())
    }

    private fun fixedContactLightningAmount(state: SendUiState): ULong? =
        state.decodedInvoice?.amountSatoshis?.takeIf { it > 0u && state.lnurl == null }

    /** What [state] pays from Spending, also while another balance is picked. */
    private fun lightningAmount(state: SendUiState): ULong =
        fixedContactLightningAmount(state) ?: state.spendingAmount ?: state.amount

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
                        lightningFeeSats = 0,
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
        val wallets = hwWalletRepo.wallets.value.sortedByDescending { it.fundingBalanceSats }
        if (wallets.isNotEmpty()) loadFeeRates()
        val state = _sendUiState.value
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
            // It can have been dropped before the tap, too, which leaves nothing to pay over Lightning.
            val isDropped = dropExpiredInvoice()
            if (isDropped || SendFundingSource.Spending !in availableFundingSources(_sendUiState.value)) {
                return@launch updateCanSwitchWallet()
            }
            sendStateGeneration++
            val previous = _sendUiState.value
            val amount = lightningAmount(previous)
            _sendUiState.update {
                it.copy(
                    payMethod = SendMethod.LIGHTNING,
                    spendingAmount = null,
                    initialSubscriptionPaymentNeedsConfirmation = it.isInitialSubscriptionPayment,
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
            estimateLightningRoutingFeesIfNeeded()
        }
    }

    private suspend fun onAmountContinue() {
        if (_sendUiState.value.isLoading) return
        val session = sendSession
        val resets = amountResets

        // Back, a dismiss or a contact's new amount while Continue waits leaves this amount behind, so Continue stops.
        fun isAmountLeft() = session != sendSession || resets != amountResets

        if (_sendUiState.value.paykitUsesUsdt) return reviewUsdtAmount(::isAmountLeft)
        if (!isAmountlessInvoiceWithinLimit()) return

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

        if (!prepareCoinSelection(session)) return

        val lnurl = _sendUiState.value.lnurl
        if (lnurl is LnurlParams.LnurlWithdraw) {
            setSendEffect(SendEffect.NavigateToWithdrawConfirm)
            return
        }
        val payLnurl = _sendUiState.value.lnurl
        // Spending may still reach a contact on-chain when its LNURL refuses the amount, so its route decides.
        if (activeContactPayment == null &&
            payLnurl is LnurlParams.LnurlPay && _sendUiState.value.payMethod == SendMethod.LIGHTNING &&
            !validateLnurlAmount(payLnurl, satsToMsat(_sendUiState.value.amount))
        ) {
            return
        }
        activeContactPayment?.let {
            val outcome = quoteContact(resets) {
                if (previewContactPayment(it, session) == null) return@quoteContact PaykitRouteOutcome.STALE
                routeSpendingPayment()
            }
            if (outcome != PaykitRouteOutcome.READY || isAmountLeft()) return
            isContactPaymentReviewed = true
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

    /** Shows [lnurl]'s too-low or too-high toast when [msats] are outside its limits; true when it accepts them. */
    private suspend fun validateLnurlAmount(lnurl: LnurlParams.LnurlPay, msats: ULong): Boolean {
        if (msats < lnurl.data.minSendable) {
            // The screen shows whole sats, so a least amount that reads the same as this one says nothing.
            val minimum = lnurl.data.minSendableSat().takeIf { it != msatCeilOf(msats) }
            toast(
                type = Toast.ToastType.ERROR,
                title = context.getString(R.string.wallet__lnurl_pay__error_min__title),
                description = minimum?.let {
                    context.getString(R.string.wallet__lnurl_pay__error_min__description)
                        .replace("{amount}", formatMoneyValue(it))
                },
                testTag = "LnurlPayAmountTooLowToast",
            )
            return false
        }
        if (msats > lnurl.data.maxSendable) {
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

    private suspend fun prepareCoinSelection(session: Long): Boolean {
        val state = _sendUiState.value
        val generation = sendStateGeneration
        val resets = amountResets
        val sheet = currentSheet.value
        if (
            state.hardwareWalletId != null ||
            state.payMethod == SendMethod.LIGHTNING ||
            state.selectedUtxos != null
        ) {
            return true
        }

        val coinSelectAuto = settingsStore.data.first().coinSelectAuto
        if (!coinSelectAuto && state.feeRates == null) {
            // The review opens on the coins picked next, so its fee rates load before those can be changed.
            quoteContact(resets) {
                _sendUiState.update { it.copy(isLoading = true) }
                loadFeeRates()
                _sendUiState.update { it.copy(isLoading = false) }
            } ?: return false
        }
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

    private suspend fun onCoinSelectionContinue(utxos: List<SpendableUtxo>) {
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
                val route = _sendUiState.value.paykitRoute
                if (route != null && !_sendUiState.value.isPaymentRequest) {
                    // Continue finds how Spending reaches the contact, so only the balance counts here.
                    return canSpendingCover(route, amount, routingFee)
                }
                if (route != null) return route.spendingOnchain != null || canPayLightning(route)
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
                    ?: walletRepo.balanceState.value.maxSendOnchainSats
                amount > Defaults.dustLimit.toULong() && (
                    amount <= maxSendable ||
                        state.hardwareWalletId?.let { retainedRetry(it, state.address)?.amountSats } == amount
                    )
            }
        }
    }

    private suspend fun retainedRetry(walletId: String, address: String): HwRetainedSend? {
        if (_sendUiState.value.contactPaymentId != null) return null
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

    private fun maxSendableLightningSats(fee: ULong = _sendUiState.value.estimatedRoutingFee): ULong {
        val max = walletRepo.balanceState.value.maxSendLightningSats
        return max.safe() - fee.safe()
    }

    private fun spendingCapacitySats(amount: ULong, fee: ULong = _sendUiState.value.estimatedRoutingFee): ULong {
        val cached = maxSendableLightningSats(fee)
        return if (amount > cached && lightningRepo.canSendWithSpark(amount.safe() + fee.safe())) amount else cached
    }

    /** Whether Spending holds [sats] for a contact. An address takes a Spark withdrawal past the Lightning limit. */
    private fun canSpendingCover(
        route: PaykitRouteUi,
        sats: ULong,
        fee: ULong = _sendUiState.value.estimatedRoutingFee,
    ): Boolean = sats <= spendingCapacitySats(sats, fee) ||
        route.onchainSats != null && lightningRepo.canWithdrawWithSpark(sats)

    private fun onPasteClick() {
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
        setSendEffect(SendEffect.NavigateToScan)
    }

    fun onScanResult(
        data: String,
        startDelay: Duration = Duration.ZERO,
        routePubkyKeys: Boolean = false,
        allowPubkyAuth: Boolean = isMainScanner,
        suppressQuickPay: Boolean = false,
        fromSendScanner: Boolean = false,
    ) {
        if (fromSendScanner && (currentSheet.value !is Sheet.Send || _contactScan.value != null)) return
        val job = launchScan(
            source = ScanSource.SCAN_RESULT,
            data = data,
            startDelay = startDelay,
            routePubkyKeys = routePubkyKeys,
            allowPubkyAuth = allowPubkyAuth,
            suppressQuickPay = suppressQuickPay,
        )
        // A read from Send's own scanner (camera, NFC or Bluetooth) belongs to this Send visit.
        if (fromSendScanner) job?.let { sendVisitScanJob = it }
    }

    private suspend fun canReadScan(scan: DeferredScan): Boolean {
        val generation = sendStateGeneration
        if (!isWalletReadyForSend(scan.walletGeneration)) return false
        if (generation == sendStateGeneration) return true
        // Initializing or dismissing Send can overlap this read. Contact navigation belongs to the sheet visit,
        // while a payment still needs the same Send state.
        if (!scan.routePubkyKeys) return false
        val contact = PubkyPublicKeyFormat.normalized(scan.data.removeLightningSchemes()) != null ||
            PubkyContactLink.publicKey(scan.data.toUri()) != null
        return contact && isPaykitUiEnabledFromSettings() && arePaykitPaymentsOn()
    }

    private suspend fun handleScan(
        request: DeferredScan,
        contactSource: ContactScanSource,
        awaitedContacts: AwaitedContacts?,
    ) = withContext(bgDispatcher) {
        if (!canReadScan(request)) return@withContext
        if (rejectPubkyAuthScan(request.data, request.allowPubkyAuth)) return@withContext

        val walletGeneration = request.walletGeneration
        val input = normalizedScanInput(request.data, request.routePubkyKeys) ?: return@withContext

        if (isUsdtPaymentInput(input.trim())) {
            handleUsdtPaymentInput(input.trim(), walletGeneration)
            return@withContext
        }

        // A contact scan delayed by admission or the scanner transition must not reset a newer Send.
        val isContact = request.routePubkyKeys && PubkyPublicKeyFormat.normalized(input) != null
        if (isContact && isPaykitUiEnabledFromSettings()) {
            val handled = handleContactScan(input, walletGeneration, awaitedContacts, contactSource)
            // Only contact navigation can survive an unlock, never the payment decoder fallback.
            if (handled || scanCrossedLock()) return@withContext
        }

        if (!resetSendState(walletGeneration = walletGeneration)) return@withContext

        val fromMainScanner = isMainScanner

        SamRockSetupRequest.parse(input)?.let {
            handleSamRockSetup(it, walletGeneration)
            return@withContext
        }

        if (SamRockSetupRequest.isProtocolUrl(input)) {
            handleInvalidSamRockSetup(input)
            return@withContext
        }

        if (PubkyAuthRequest.isProtocolUrl(input)) {
            if (isPaykitUiEnabledFromSettings()) {
                handlePubkyAuth(input, walletGeneration)
            } else {
                actIfCurrent(walletGeneration) {
                    hideSheet()
                    toast(
                        type = Toast.ToastType.ERROR,
                        title = context.getString(R.string.other__scan_err_decoding),
                        description = context.getString(R.string.other__scan__error__generic),
                    )
                }
            }
            return@withContext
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
                val safeLogInput = SamRockSetupRequest.sanitizedDescription(input) ?: input
                Logger.error("Failed to decode scan data: '$safeLogInput'", it, context = TAG)
            }
            .onSuccess { Logger.info("Handling decoded scan data: $it", context = TAG) }
            .getOrNull()

        currentCoroutineContext().ensureActive()
        if (!canPrepareSend(walletGeneration)) {
            return@withContext
        }
        handleDecodedScan(scan, input, fromMainScanner, request.suppressQuickPay, walletGeneration)
    }

    private suspend fun handleContactScan(
        input: String,
        walletGeneration: Long?,
        awaitedContacts: AwaitedContacts?,
        source: ContactScanSource,
    ): Boolean = coroutineScope {
        var signIn = if (awaitedContacts != null) awaitedContacts.signIn else pubkyRepo.currentSignIn()
        val paymentsOn = arePaykitPaymentsOn()
        val admitted = withContext(Dispatchers.Main.immediate) {
            if (awaitedContacts != null && source.visit == sheetVisit) sheetTransitionJob?.join()
            if (!canPresentContactScan(source, walletGeneration, isAwaitedLink = awaitedContacts != null)) {
                return@withContext false
            }
            val current = pubkyRepo.currentSignIn()
            if ((awaitedContacts != null || signIn != null) && current != signIn) return@withContext false
            signIn = current
            if (awaitedContacts == null && source.sheet != null && currentSheet.value == null) return@withContext false
            if ((source.sheet as? Sheet.Send)?.hardwareWalletId != null || activeHardwareWalletId != null) {
                rejectHardwarePaymentTarget()
                return@withContext false
            }
            // End the scanner visit so camera and NFC cannot keep reading behind the dialog or after Back.
            if (paymentsOn && currentSheet.value is Sheet.Send && awaitedContacts == null) hideSheet()
            true
        }
        if (!admitted) return@coroutineScope true
        if (!paymentsOn) return@coroutineScope false
        if (awaitedContacts != null) {
            return@coroutineScope openScannedContact(input, walletGeneration, source, signIn, isAwaitedLink = true)
        }
        val lookup = async(start = CoroutineStart.UNDISPATCHED) {
            openScannedContact(input, walletGeneration, source, signIn, isAwaitedLink = false)
        }
        try {
            if (!lookup.isCompleted) {
                // Publish on Main with the receipt so a late dialog cannot cover it.
                withContext(Dispatchers.Main.immediate) {
                    if (!isContactScanCurrent(source, isAwaitedLink = false)) {
                        lookup.cancel()
                    } else if (!lookup.isCompleted) {
                        _contactScan.value = ContactScan(lookup)
                    }
                }
            }
            lookup.join()
            lookup.isCancelled || lookup.await()
        } finally {
            _contactScan.update { null }
        }
    }

    private suspend fun openScannedContact(
        input: String,
        walletGeneration: Long?,
        source: ContactScanSource,
        initialSignIn: PubkySignIn?,
        isAwaitedLink: Boolean,
    ): Boolean {
        var signIn = initialSignIn
        val ready = isAwaitedLink || withTimeoutOrNull(PubkyService.AUTHORIZATION_TIMEOUT) {
            pubkyRepo.awaitInitialization()
            val restored = pubkyRepo.currentSignIn()
            if (signIn != null && signIn != restored) return@withTimeoutOrNull false
            signIn = restored
            awaitContactDataForDeeplink(isContactLink = true, key = input)
        } ?: false
        if (!isWalletReadyForSend(walletGeneration) || !isContactScanCurrent(source, isAwaitedLink) ||
            pubkyRepo.currentSignIn() != signIn
        ) {
            return true
        }
        val route = if (ready) pubkyKeyRoute(input, walletGeneration) else null
        return withContext(Dispatchers.Main.immediate) {
            if (!canPresentContactScan(source, walletGeneration, isAwaitedLink) ||
                pubkyRepo.currentSignIn() != signIn
            ) {
                return@withContext true
            }
            when (route) {
                PubkyKeyRoute.Dropped -> Unit
                PubkyKeyRoute.None -> return@withContext false
                is PubkyKeyRoute.Open -> {
                    hideSheet()
                    _mainScreenEffect.emit(MainScreenEffect.Navigate(route.route))
                }
                null -> {
                    Logger.warn("Failed to load contacts for a scanned pubky key", context = TAG)
                    hideSheet()
                    toast(
                        type = Toast.ToastType.ERROR,
                        title = context.getString(R.string.other__scan_err_decoding),
                        description = context.getString(R.string.other__scan__error__generic),
                    )
                }
            }
            true
        }
    }

    private val isReceiptVisible get() = transactionSheet.value != NewTransactionSheetDetails.EMPTY

    private fun isContactScanCurrent(source: ContactScanSource, isAwaitedLink: Boolean): Boolean {
        if (source.visit != sheetVisit) return false
        // Unlock can finish before contact loading. Keep that link unless a newer input is waiting.
        if (isAwaitedLink) return _isAuthenticated.value && (!scanCrossedLock() || !hasDeferredScan())
        return !scanCrossedLock() && source.receiptVisit == receiptVisit && !isReceiptVisible
    }

    private suspend fun canPresentContactScan(
        source: ContactScanSource,
        walletGeneration: Long?,
        isAwaitedLink: Boolean,
    ) = isWalletReadyForSend(walletGeneration) && isContactScanCurrent(source, isAwaitedLink) &&
        sheetTransitionJob?.isActive != true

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
            actIfCurrent(walletGeneration) {
                toast(
                    type = Toast.ToastType.ERROR,
                    title = context.getString(R.string.other__qr_error_header),
                    description = context.getString(R.string.other__qr_error_text),
                )
            }
            return
        }
        if (!isUsdtEnabled.value) {
            actIfCurrent(walletGeneration) { requestUsdtEnable { handleUsdtPaymentInput(input, walletGeneration) } }
            return
        }
        val amount = request.amount?.let { PaykitAmount(PaykitAsset.USDT, it).value }.orEmpty()
        actIfCurrent(walletGeneration) {
            hideSheet()
            mainScreenEffect(MainScreenEffect.Navigate(Routes.UsdtPayment(request.recipient, amount))) {
                canPrepareSend(walletGeneration)
            }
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
            is Scanner.LnurlWithdraw -> handleNonPaymentScan {
                onScanLnurlWithdraw(scan.data, fromMainScanner, walletGeneration)
            }
            is Scanner.LnurlAuth -> handleNonPaymentScan {
                onScanLnurlAuth(scan.data, fromMainScanner, walletGeneration)
            }
            is Scanner.LnurlChannel -> handleNonPaymentScan { onScanLnurlChannel(scan.data) }
            is Scanner.NodeId -> handleNonPaymentScan { onScanNodeId(scan) }
            else -> {
                hideSheet()
                val logMessage =
                    if (scan == null) "Failed to decode scan data" else "Received unhandled scan data '$scan'"
                Logger.warn(logMessage, context = TAG)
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

    private suspend fun handleSamRockSetup(setup: SamRockSetupRequest, walletGeneration: Long?) {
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

        if (!isScanCurrent(walletGeneration)) return
        showSheet(Sheet.BTCPayConnection(setup)) { canPrepareSend(walletGeneration) }
    }

    private suspend fun handleInvalidSamRockSetup(input: String) {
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
        action()
    }

    private suspend fun rejectPubkyAuthScan(
        input: String,
        allowPubkyAuth: Boolean,
    ): Boolean {
        val unwrappedInput = input.removeLightningSchemes()
        if (!PubkyAuthRequest.isProtocolUrl(unwrappedInput)) return false
        if (allowPubkyAuth && input == unwrappedInput) return false
        toast(
            type = Toast.ToastType.ERROR,
            title = context.getString(R.string.other__qr_error_header),
            description = context.getString(R.string.other__qr_error_text),
        )
        return true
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
            hideSheet()
            toast(
                type = Toast.ToastType.ERROR,
                title = context.getString(R.string.other__scan_err_decoding),
                description = context.getString(R.string.wallet__error_invalid_bitcoin_address),
                testTag = "InvalidAddressToast",
            )
            return
        }

        if (NetworkValidationHelper.isNetworkMismatch(validatedAddress.network.toLdkNetwork(), Env.network)) {
            hideSheet()
            toast(
                type = Toast.ToastType.ERROR,
                title = context.getString(R.string.other__scan_err_decoding),
                description = context.getString(R.string.other__scan__error__generic),
                testTag = "InvalidAddressToast",
            )
            return
        }
        val session = sendSession
        val visit = sendVisit
        val hardwareWalletId = activeHardwareWalletId
        // Another payment can open over a hardware wallet's own Send whenever this waits.
        val requireHardwareSend = {
            if (hardwareWalletId != null && isSendOver(session, visit)) {
                throw CancellationException("Send of the code is over")
            }
        }
        val hardwareCodeInvoice = if (hardwareWalletId != null) decodeBolt11Param(invoice.params) else null
        val earlier = hardwareCodeInvoice?.earlierSend(forHardware = true)?.getOrNull()
        if (hardwareWalletId != null) requireCurrentPaymentPreparation(walletGeneration)
        requireHardwareSend()
        if (earlier != null) return refuseHardwareSend(session, visit, earlier)
        // With no amount the next screen is Amount, so it opens on the cached estimate and the exact maximum, which
        // syncs the hardware wallet first, follows there instead of holding Continue for that sync.
        val defersHardwareMax = hardwareWalletId != null && invoice.amountSatoshis == 0uL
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
            walletRepo.balanceState.value.maxSendOnchainSats
        }
        var maxSendOnchain = maxSendOnchainWithRetainedRetry(
            maximumAvailableOnchainSats(selectedMaxSendOnchain, hardwareWalletId),
            hardwareWalletId,
            invoice.address,
            invoice.amountSatoshis,
        )

        var hasOpenQuickPay = false
        var isAsked = false
        var wasSentBefore: Boolean? = false
        var lnInvoice = if (hardwareWalletId == null) {
            extractViableLightningInvoice(
                params = invoice.params,
                walletGeneration = walletGeneration,
                onAsked = {
                    isAsked = true
                    wasSentBefore = it
                },
            ) {
                hasOpenQuickPay = it.amountSatoshis > 0uL && it.hasOpenQuickPay()
                hasOpenQuickPay
            }
        } else {
            null
        }
        if (lnInvoice != null && !hasOpenQuickPay && !isAsked) {
            // Only one that can't be paid now was asked about above
            wasSentBefore = lnInvoice.wasSentBefore()
            requireCurrentPaymentPreparation(walletGeneration)
        }
        // The look can outlast the invoice, and one never sent leaves the address to pay
        if (!hasOpenQuickPay && wasSentBefore == false && lnInvoice?.hasExpiredByNow() == true) lnInvoice = null
        if (wasSentBefore == true && lnInvoice != null) {
            // Its swipe shows the earlier payment. Savings is not offered: it could pay the code a second time.
            reviewLightningInvoice(lnInvoice, scanResult, fromMainScanner, walletGeneration)
            return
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
        val amount = lnInvoice?.amountSatoshis?.takeIf { it > 0uL } ?: invoice.amountSatoshis
        val fixedOnchainAmount = invoice.amountSatoshis.takeIf { it > 0uL }
        // A request below the on-chain minimum is refused on its amount alone, without waiting for the live max.
        val isBelowUriMinimum = lnInvoice == null && amount in 1uL..Defaults.dustLimit.toULong()
        if (lnInvoice == null && !isBelowUriMinimum) {
            maxSendOnchain = liveMaxSendOnchain(
                cachedMax = maxSendOnchain,
                amountSats = invoice.amountSatoshis,
                hardwareWalletId = hardwareWalletId,
                walletGeneration = walletGeneration,
            )
        }
        requireHardwareSend()
        _sendUiState.update {
            it.copy(
                address = invoice.address,
                addressInput = scanResult,
                isAddressInputValid = true,
                amount = amount,
                isUnified = hardwareWalletId == null && lnInvoice != null &&
                    (fixedOnchainAmount ?: amount) <= maxSendOnchain && maxSendOnchain > 0u,
                decodedInvoice = lnInvoice,
                payMethod = if (hardwareWalletId != null) {
                    SendMethod.ONCHAIN
                } else {
                    lnInvoice?.let { SendMethod.LIGHTNING } ?: SendMethod.ONCHAIN
                },
                hardwareWalletId = hardwareWalletId,
                hardwareAvailableSats = selectedMaxSendOnchain.takeIf { hardwareWalletId != null } ?: 0uL,
                hardwareCodeInvoice = hardwareCodeInvoice,
                fixedOnchainAmount = fixedOnchainAmount,
            )
        }
        updateCanSwitchWallet()

        val lnAmountSats = lnInvoice?.amountSatoshis ?: 0u
        if (lnAmountSats > 0u) {
            Logger.info("Found amount in unified invoice, checking QuickPay conditions", context = TAG)

            val quickPayHandled = handleQuickPayIfApplicable(
                amountSats = lnAmountSats,
                invoice = lnInvoice,
                fromMainScanner = fromMainScanner,
                // QuickPay pays without a review, so not while nobody can tell of an earlier send
                suppressQuickPay = suppressQuickPay || wasSentBefore == null,
                codeAddress = invoice.address,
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
                return
            }
            toast(
                type = Toast.ToastType.ERROR,
                title = context.getString(R.string.other__pay_insufficient_savings),
                description = context.getString(R.string.other__pay_insufficient_savings_description),
                testTag = "InsufficientSavingsToast",
            )
            return
        }

        // Check if on-chain invoice amount exceeds available balance
        if (
            invoice.amountSatoshis > 0uL &&
            invoice.amountSatoshis > maxSendOnchain &&
            _sendUiState.value.payMethod == SendMethod.ONCHAIN
        ) {
            val shortfall = invoice.amountSatoshis - maxSendOnchain
            toast(
                type = Toast.ToastType.ERROR,
                title = context.getString(R.string.other__pay_insufficient_savings),
                description = context.getString(R.string.other__pay_insufficient_savings_amount_description)
                    .replace("{amount}", formatMoneyValue(shortfall)),
                testTag = "InsufficientSavingsToast",
            )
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
        if (_sendUiState.value.payMethod != SendMethod.ONCHAIN) return false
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
            actIfCurrent(walletGeneration) {
                toast(
                    type = Toast.ToastType.ERROR,
                    title = context.getString(R.string.other__pay_insufficient_savings),
                    description = context.getString(R.string.other__pay_insufficient_savings_description),
                    testTag = "InsufficientSavingsToast",
                )
            }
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
     * Savings cached from the last run can predate a deposit, so until the node has synced a refusal waits for the node
     * and its fresh balances instead of turning the recipient away. A hardware wallet reads its own balance.
     */
    private suspend fun liveMaxSendOnchain(
        cachedMax: ULong,
        amountSats: ULong,
        hardwareWalletId: String?,
        walletGeneration: Long?,
    ): ULong {
        if (hardwareWalletId != null) return cachedMax
        // Re-read: a Lightning check before this one can have waited for the node while Savings was published
        val currentMax = maximumAvailableOnchainSats(walletRepo.balanceState.value.maxSendOnchainSats, null)
        val refuses = currentMax == 0uL || amountSats > currentMax
        if (!refuses) return currentMax
        if (hasSyncedSavings()) {
            // The node's sync can end before its balances are published: derive them from the node now
            walletRepo.syncBalances()
        } else {
            showingNodeWait {
                lightningRepo.awaitPendingNodeStart()
                walletRepo.syncNodeAndWallet()
            }
        }
        // A sync already running makes another return at once: its deposit is applied only when it ends
        if (lightningRepo.lightningState.value.isSyncingWallet) {
            showingNodeWait {
                lightningRepo.lightningState.first { !it.isSyncingWallet }
                walletRepo.syncBalances()
            }
        }
        requireCurrentPaymentPreparation(walletGeneration)
        return maximumAvailableOnchainSats(walletRepo.balanceState.value.maxSendOnchainSats, null)
    }

    private fun hasSyncedSavings(): Boolean = lightningRepo.lightningState.value.hasSyncedSavings

    private fun maximumAvailableOnchainSats(selectedMax: ULong, hardwareWalletId: String?): ULong =
        if (hardwareWalletId == null) maxOf(selectedMax, maximumHardwareFundingBalanceSats()) else selectedMax

    private fun rejectHardwarePaymentTarget() {
        toast(
            type = Toast.ToastType.WARNING,
            title = context.getString(R.string.hardware__send_onchain_only_title),
            description = context.getString(hardwareOnchainOnlyTextRes()),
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
        if (state.usdtRecipient != null) add(SendFundingSource.Usdt)
        if (
            state.isUnified || state.decodedInvoice != null || state.lnurl is LnurlParams.LnurlPay ||
            state.paykitRoute?.lightningSats != null || state.paykitRoute?.onchainSats != null && !isSpendingEmpty()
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

    private fun rejectExpiredInvoiceScan() {
        hideSheet()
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

        val amount = invoice.amountSatoshis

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
        awaitFirstNodeRun(amount.coerceAtLeast(1u), hasAwaitedNodeId = !replaysOpenQuickPay)
        waitForUsableChannels(walletGeneration, amount.coerceAtLeast(1u))
        // The waits can outlast the invoice
        if (invoice.hasExpiredByNow()) {
            rejectExpiredInvoiceScan()
            return
        }
        val isOwnSparkInvoice = !replaysOpenQuickPay && invoice.isOwnSparkInvoice()
        requireCurrentPaymentPreparation(walletGeneration)
        if (isOwnSparkInvoice) {
            rejectOwnInvoiceScan()
            return
        }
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
            actIfCurrent(walletGeneration) {
                toast(
                    type = Toast.ToastType.ERROR,
                    title = context.getString(R.string.other__pay_insufficient_spending),
                    description = context.getString(R.string.other__pay_insufficient_spending_amount_description)
                        .replace("{amount}", formatMoneyValue(shortfall)),
                    testTag = "InsufficientSpendingToast",
                )
                hideSheet()
            }
            return
        }

        reviewLightningInvoice(invoice, scanResult, fromMainScanner, walletGeneration)
    }

    private suspend fun reviewLightningInvoice(
        invoice: LightningInvoice,
        scanResult: String,
        fromMainScanner: Boolean,
        walletGeneration: Long?,
    ) {
        val amount = invoice.amountSatoshis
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
        waitForUsableChannels(walletGeneration, displaySats.coerceAtLeast(1u))
        if (!lightningRepo.canSend(displaySats.coerceAtLeast(1u))) {
            actIfCurrent(walletGeneration) {
                toast(
                    type = Toast.ToastType.WARNING,
                    title = context.getString(R.string.other__lnurl_pay_error),
                    description = context.getString(R.string.other__lnurl_pay_error_no_capacity),
                )
                hideSheet()
            }
            return
        }

        val initialAmount = if (isFixed) displaySats else 0u

        _sendUiState.update {
            it.copy(
                amount = initialAmount,
                // The review takes no swipe until QuickPay, which pays without one, is ruled out.
                isAmountInputValid = false,
                payMethod = SendMethod.LIGHTNING,
                lnurl = LnurlParams.LnurlPay(data),
            )
        }

        if (isFixed) {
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

    private suspend fun onScanLnurlWithdraw(
        data: LnurlWithdrawData,
        fromMainScanner: Boolean,
        walletGeneration: Long?,
    ) {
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

        if (data.hasOneAmount()) {
            delay(TRANSITION_SCREEN_MS)
            navigateToSendRoute(
                fromMainScanner,
                SendRoute.WithdrawConfirm,
                SendEffect.NavigateToWithdrawConfirm,
                walletGeneration,
            )
            return
        }

        navigateToSendRoute(fromMainScanner, SendRoute.Amount, SendEffect.NavigateToAmount, walletGeneration)
    }

    @VisibleForTesting
    internal suspend fun onScanLnurlAuth(data: LnurlAuthData, fromMainScanner: Boolean, walletGeneration: Long?) {
        Logger.debug("LNURL: $data", context = TAG)
        if (!fromMainScanner) {
            hideSheet()
            delay(TRANSITION_SCREEN_MS)
        }
        if (!isScanCurrent(walletGeneration)) return
        showSheet(Sheet.LnurlAuth(domain = data.domain, lnurl = data.uri, k1 = data.k1)) {
            canPrepareSend(walletGeneration)
        }
    }

    private suspend fun navigateToSendRoute(
        fromMainScanner: Boolean,
        route: SendRoute,
        effect: SendEffect,
        walletGeneration: Long? = connectionRecovery.currentGeneration(),
    ) {
        if (!canPrepareSend(walletGeneration)) return
        if (fromMainScanner) {
            if (isScanCurrent(walletGeneration)) showSheet(Sheet.Send(route)) { canPrepareSend(walletGeneration) }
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

    private fun onScanLnurlChannel(data: LnurlChannelData) {
        Logger.debug("LNURL: $data", context = TAG)
        hideSheet() // hide scan sheet if opened
        mainScreenEffect(
            MainScreenEffect.Navigate(
                Routes.LnurlChannel(uri = data.uri, callback = data.callback, k1 = data.k1)
            )
        )
    }

    private fun onScanNodeId(data: Scanner.NodeId) {
        // TODO uncomment when bitkit-core is no longer hardcoding MAINNET as network
        //  or remove this check altogether if it's not possible to implement it reliably in rust.
        //  see: https://github.com/synonymdev/bitkit-core/blob/fc432888016a1bf61aa9bfbee908513e9a33f9b9/src/modules/scanner/implementation.rs#L77
        // val network = data.network
        // val appNetwork = Env.network.toCoreNetworkType()
        // if (network != appNetwork) {
        //     toast(
        //         type = Toast.ToastType.WARNING,
        //         title = context.getString(R.string.other__qr_error_network_header),
        //         description = context.getString(R.string.other__qr_error_network_text)
        //             .replace("{selectedNetwork}", appNetwork.name)
        //             .replace("{dataNetwork}", network.name),
        //     )
        //     return
        // }
        hideSheet() // hide scan sheet if opened
        val nextRoute = Routes.ExternalConnection(data.url)
        mainScreenEffect(MainScreenEffect.Navigate(nextRoute))
    }

    /** Whether the wallet is locked, or locked since the running scan started: whoever unlocked did not confirm it. */
    private fun scanCrossedLock(): Boolean =
        !_isAuthenticated.value || scanLockGeneration.let { it != null && it != lockGeneration }

    private suspend fun handleQuickPayIfApplicable(
        amountSats: ULong,
        fromMainScanner: Boolean,
        suppressQuickPay: Boolean,
        lnurlPay: LnurlPayData? = null,
        invoice: LightningInvoice? = null,
        hasOpenQuickPay: Boolean = false,
        codeAddress: String? = null,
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
        val canApply = hasOpenQuickPay ||
            canApplyQuickPay(amountSats) && (codeAddress == null || !mayBePaidOnchain(codeAddress))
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
                QuickPayData.Bolt11(sats = amountSats, bolt11 = decodedInvoice.bolt11)
            }
        }

        _quickPayData.update {
            QuickPayRequest(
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
        return quickPayRepo.canApply(amountSats).getOrDefault(false)
    }

    private fun resetAmountInput() {
        _sendUiState.update { state ->
            if (!state.isAmountEditable) return@update state
            state.copy(
                amount = 0u,
                isAmountInputValid = false,
                isMaxAmount = false,
                isHardwareMax = false,
            )
        }
    }

    private fun onSwipeToPay(session: Long, approved: SwipedSend? = null) {
        Logger.debug("Swipe to pay event, checking send confirmation conditions", context = TAG)
        // A payment link can open another send at any time, and a swipe pays only the one it was made on.
        if (session != sendSession) return
        if (!_sendUiState.value.isAmountInputValid || !_sendUiState.value.isHardwareReviewReady) {
            // Its circle waits at the end, so it goes back rather than staying there with nothing running.
            setSendEffect(SendEffect.ReviewAgain)
            return
        }
        swipedSend = approved ?: _sendUiState.value.let {
            SwipedSend(
                session = session,
                amount = it.amount,
                source = it.selectedFundingSource(),
                onchainFee = it.onchainFeeUi,
                comment = it.comment,
                tags = it.selectedTags,
                needsConfirmation = it.initialSubscriptionPaymentNeedsConfirmation,
            )
        }
        isSwipeUnchecked = true
        viewModelScope.launch {
            whileSendSwipeRuns(session) {
                val review = preparedFeeReview
                if (review == null && !prepareCoinSelection(session)) return@whileSendSwipeRuns
                val amount = _sendUiState.value.amount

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

    private fun isSwipeOfEarlierSend() = swipedSend?.let { it.session != sendSession } == true

    /**
     * Whether the amount, the balance, the comment or a tag is another one than the swipe of this send approved, or
     * the balance was for a while in a first payment that goes out by itself.
     */
    private fun SendUiState.differsFromSwiped() = swipedSend?.takeIf { it.session == session }
        ?.let {
            amount != it.amount || selectedFundingSource() != it.source || comment != it.comment ||
                selectedTags != it.tags || initialSubscriptionPaymentNeedsConfirmation != it.needsConfirmation
        } == true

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

    /** Pays the first payment of a subscription by itself, or leaves its review to the user where it can't tell all. */
    private fun onStartInitialSubscriptionPayment() {
        val state = _sendUiState.value
        if (!takeInitialSubscriptionPaymentStart()) return
        val session = sendSession
        viewModelScope.launch {
            val isFeeKnown = state.payMethod != SendMethod.ONCHAIN || awaitOnchainFee()
            if (session != sendSession) return@launch
            val current = _sendUiState.value
            // The refresh it waited for can find that Savings no longer covers the amount, which a swipe ignores, and
            // the user can pick another balance meanwhile.
            val canPay = isFeeKnown && current.isAmountInputValid && current.shouldAutomaticallyPay
            val picksCoins = state.payMethod == SendMethod.ONCHAIN && current.selectedUtxos == null
            if (!canPay || picksCoins) {
                _sendUiState.update { it.copy(initialSubscriptionPaymentNeedsConfirmation = true) }
            }
            if (!canPay) return@launch
            keepSwipedContactWay()
            onSwipeToPay(session)
        }
    }

    /** Whether the payment on review goes out by itself, as the first of a subscription. Said once for each review. */
    fun takeInitialSubscriptionPaymentStart(): Boolean {
        val state = _sendUiState.value
        if (!state.initialSubscriptionPaymentAutoStartPending) return false
        _sendUiState.update { it.copy(initialSubscriptionPaymentAutoStartPending = false) }
        return state.shouldAutomaticallyPay
    }

    private suspend fun awaitOnchainFee(): Boolean {
        while (true) {
            val job = onchainSendRefreshJob?.takeIf { it.isActive } ?: break
            job.join()
        }
        val state = _sendUiState.value
        if (state.onchainFeeUi.sats == null) return false
        return state.selectedUtxos != null || !settingsStore.data.first().coinSelectAuto
    }

    /** The user left the PIN or a warning of a subscription's first payment, and is subscribed all the same. */
    private fun onCancelInitialSubscriptionPayment() {
        if (!_sendUiState.value.isInitialSubscriptionPayment) return
        setSendEffect(SendEffect.NavigateToError(contactPaymentFailure(attempt = null)))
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
        // An on-chain endpoint paid from Spending takes the amount and its fee from there.
        val spendingOnchain = _sendUiState.value.spendingOnchain
        val spentSats = spendingOnchain?.let { amountSats.safe() + it.feeSats.safe() } ?: amountSats
        val balanceToCheck = when (_sendUiState.value.payMethod) {
            SendMethod.ONCHAIN -> {
                _sendUiState.value.hardwareAvailableSats
                    .takeIf { _sendUiState.value.hardwareWalletId != null }
                    ?: walletRepo.balanceState.value.maxSendOnchainSats
            }
            SendMethod.LIGHTNING -> {
                // Another payment, as one under an allowance, can have spent much of it since the review opened.
                walletRepo.refreshMaxSendLightning()
                walletRepo.balanceState.value.maxSendLightningSats
            }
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

        if (_sendUiState.value.payMethod != SendMethod.ONCHAIN && spendingOnchain == null) return

        val totalFee = if (preparedFeeSats != null) {
            preparedFeeSats
        } else if (spendingOnchain != null) {
            spendingOnchain.feeSats
        } else if (_sendUiState.value.hardwareWalletId != null) {
            _sendUiState.value.onchainFeeUi.sats?.toULong() ?: return
        } else {
            // A max send shows its drain's fee, which is the one it is approved at. So does a payment to a contact,
            // whose fee is that of the coins it was quoted for.
            _sendUiState.value.onchainFeeUi.sats?.toULong()
                ?.takeIf { _sendUiState.value.isMaxAmount || activeContactPayment != null }
                ?: lightningRepo.calculateTotalFee(
                    amountSats = amountSats,
                    address = _sendUiState.value.address,
                    speed = _sendUiState.value.speed,
                    utxosToSpend = _sendUiState.value.selectedUtxos,
                    feeRates = _sendUiState.value.feeRates,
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

    /** Whether the sheet just opened, or a warning or the PIN closes over the review, as the payment begins. */
    private suspend fun isScreenChangingBeforePayment(): Boolean = with(_sendUiState.value) {
        isInitialSubscriptionPayment || confirmedWarnings.isNotEmpty() || settingsStore.data.first().requiresPaymentAuth
    }

    private suspend fun proceedWithPayment() {
        // Not the fee on screen now, which a refresh can replace while the PIN is entered. A swipe made without a fee
        // approved none, so the fee is reviewed.
        val swiped = swipedSend?.takeIf { it.session == sendSession }
        val reviewedFee = swiped?.onchainFee ?: _sendUiState.value.onchainFeeUi
        val reviewedOnchainFeeSats = reviewedFee.sats?.toULong() ?: 0uL
        val session = swipedSend?.session ?: sendSession
        val generation = sendStateGeneration
        if (isScreenChangingBeforePayment()) delay(SCREEN_TRANSITION_DELAY)
        if (session != sendSession) return

        activeContactPayment?.let {
            if (generation == sendStateGeneration) proceedWithContactPayment(it, reviewedFee)
            return
        }

        // An invoice is paid at its own amount, so one that asks for another than the review showed is refused.
        if (_sendUiState.value.run { fixedLightningAmount?.let { it != amount } == true || isRefusedByLnurl() }) {
            toastPaykitRefusal(PaykitRefusal.CHANGED)
            return returnToReview()
        }
        // Paying again an invoice already paid sends nothing: its earlier send of the same invoice is the receipt, with
        // the amount it paid. A repeat nothing backs, as with another invoice sharing the payment hash, is refused.
        val repeat = lightningRepeat()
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
            )
            return
        }

        if (showOnchainSendOfCode(session) || session != sendSession) return

        val reviewed = _sendUiState.value
        if (reviewed.paysLnurl && reviewed.lnurl is LnurlParams.LnurlPay) {
            if (asksToReviewAgain(reviewed)) return
            lightningRepo.fetchLnurlInvoice(
                data = reviewed.lnurl.data,
                amountMsats = reviewed.lnurl.data.callbackAmountMsats(reviewed.amount),
                comment = reviewed.comment.takeIf { it.isNotEmpty() },
            ).also {
                if (session != sendSession) return
            }.onSuccess { invoice ->
                keepLnurlInvoice(invoice, session)
            }.onFailure {
                val message = getLnurlInvoiceFetchErrorMessage(it)
                handlePaymentPreparationFailure(AppError(message, it))
                return
            }
        }

        // Read before the session is checked, as a link opened meanwhile replaces the state.
        val send = _sendUiState.value
        if (session != sendSession) return
        if (asksToReviewAgain(send)) return
        when (send.payMethod) {
            SendMethod.ONCHAIN -> proceedWithOnchainPayment(
                send,
                send.amount,
                reviewedOnchainFeeSats,
                session,
            )

            SendMethod.LIGHTNING -> proceedWithLightningPayment(
                send,
                send.amount,
                session,
            )
        }
    }

    /** Asks to review [send] again when it isn't what the swipe approved. Returns whether it did. */
    private fun asksToReviewAgain(send: SendUiState): Boolean {
        if (!send.differsFromSwiped()) return false
        logReviewChanged()
        returnToReview()
        return true
    }

    private fun returnToReview() {
        confirmedSendSession = null
        setSendEffect(SendEffect.ReviewAgain)
    }

    /** Whether the LNURL to be paid doesn't accept the amount. A fixed one accepts only its own, in whole sats. */
    private fun SendUiState.isRefusedByLnurl(): Boolean {
        val pay = (lnurl as? LnurlParams.LnurlPay)?.data?.takeIf { paysLnurl } ?: return false
        if (pay.isFixedAmount()) return amount != pay.minSendableSat()
        return amount !in pay.minSendableSat()..pay.maxSendableSat()
    }

    private fun keepLnurlInvoice(invoice: LightningInvoice, session: Long) = _sendUiState.update {
        if (it.session == session) it.copy(decodedInvoice = invoice) else it
    }

    private suspend fun proceedWithOnchainPayment(
        send: SendUiState,
        amount: ULong,
        reviewedFeeSats: ULong,
        session: Long,
    ) {
        var sendAttempted = false
        sendOnchain(
            send = send,
            amount = amount,
            beforeSendAttempt = { sendAttempted = true },
            approvedMiningFeeSats = reviewedFeeSats,
            reviewHigherFee = { reviewPreparedFee(it, reviewedFeeSats, session) },
        ).onSuccess { outcome ->
            when (outcome) {
                is OnchainSendOutcome.Accepted -> {
                    Logger.info("Accepted on-chain send '${outcome.txid}'", context = TAG)
                    onSendSuccess(
                        NewTransactionSheetDetails(
                            type = NewTransactionSheetType.ONCHAIN,
                            direction = NewTransactionSheetDirection.SENT,
                            paymentHashOrTxId = outcome.txid,
                            sats = (outcome.amountSats ?: amount).toLong(),
                            isLoadingDetails = true,
                        ),
                        isReplaced = isSendReplaced(session),
                    )
                    withContext(NonCancellable) {
                        lightningRepo.completeAcceptedOrdinaryFollowup(outcome.txid)
                    }
                    lightningRepo.sync()
                    activityRepo.syncActivities()
                    if (session == sendSession) _successSendUiState.update { it.copy(isLoadingDetails = false) }
                }

                is OnchainSendOutcome.Rejected -> {
                    toast(
                        type = Toast.ToastType.ERROR,
                        title = context.getString(R.string.wallet__error_sending_title),
                        description = outcome.reason,
                    )
                    showUnresolvedOnchainSend(
                        session,
                        outcome.txid,
                        amount,
                        refusalReason = outcome.reason
                    )
                }

                is OnchainSendOutcome.Unknown -> {
                    showUnresolvedOnchainSend(session, outcome.txid, amount)
                }
            }
        }.onFailure { error ->
            handleOnchainPaymentFailure(
                error = error,
                amount = amount,
                sendAttempted = sendAttempted,
                session = session,
            )
        }
    }

    private suspend fun handleOnchainPaymentFailure(
        error: Throwable,
        amount: ULong,
        sendAttempted: Boolean,
        session: Long,
    ) {
        val unresolved = error is OnchainSendPendingError || error is OnchainSendBlockedError ||
            error is OnchainSendAttemptUnreadableError ||
            (sendAttempted && error !is OnchainSendNotDispatchedError)
        if (!unresolved) {
            showOnchainPaymentFailure(error, session)
            return
        }
        Logger.warn("On-chain payment outcome is uncertain after send started", error, context = TAG)
        val previous = (error as? OnchainSendBlockedError)?.attempt
        if (previous != null && previous.hasPositiveEvidence && previous.txid != null && !previous.isTransfer) {
            // Finish the earlier payment, but this blocked confirmation did not send the new payment.
            runSuspendCatching { lightningRepo.completeAcceptedOrdinaryFollowup(previous.txid) }
                .onFailure { Logger.warn("Failed to finish earlier ordinary send locally", it, context = TAG) }
            notifyBlockedByEarlierSend()
            if (isSendShown(session)) hideSheet()
            return
        }
        // This payment was never sent, and the screen would show the one before it.
        if (previous != null && isSendReplaced(session)) return notifyBlockedByEarlierSend()
        previous?.refusalReason?.let {
            toast(
                type = Toast.ToastType.ERROR,
                title = context.getString(R.string.wallet__error_sending_title),
                description = it,
            )
        }
        // "Subscribed" is shown only for the first payment itself, not for another one that blocked it.
        val requestKey = activeContactPayment?.request?.key
        val paysRequest = previous != null && requestKey != null && paykitSavingsRetry.paysFor(previous) == requestKey
        if (previous != null && session == sendSession) {
            _sendUiState.update {
                it.copy(
                    address = previous.address,
                    amount = previous.amountSats,
                    isInitialSubscriptionPayment = it.isInitialSubscriptionPayment && paysRequest,
                )
            }
        }
        showUnresolvedOnchainSend(
            session = session,
            txid = (error as? OnchainSendPendingError)?.txid ?: previous?.txid,
            amount = previous?.amountSats ?: amount,
            requestId = previous?.requestId,
            refusalReason = previous?.refusalReason,
        )
    }

    private fun isSendShown(session: Long) = session == sendSession && currentSheet.value is Sheet.Send

    /** Whether the Send of [session] closed or shows another payment by now, which no screen of that one may cover. */
    private fun isSendReplaced(session: Long) = session != sendSession

    /** As [isSendReplaced], and already once another payment opens Send anew, which can take long to get ready. */
    private fun isSendOver(session: Long, visit: Long) = isSendReplaced(session) || visit != sendVisit

    private fun showOnchainPaymentFailure(
        error: Throwable,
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
        Logger.error("Error sending onchain payment", error, context = TAG)
        // A node that isn't running speaks in developer messages; they stay in the log.
        val nodeError = if (error is OnchainSendNotDispatchedError) error.cause else error
        toast(
            type = Toast.ToastType.ERROR,
            title = context.getString(R.string.wallet__error_sending_title),
            description = if (nodeError?.isNodeUnavailable() == true) {
                context.getString(R.string.other__try_again)
            } else {
                error.message ?: context.getString(R.string.common__error_body)
            },
        )
        if (isSendShown(session)) hideSheet()
    }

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
            if (isInBackground.value) {
                isInBackground.first { !it }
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
        // Blocktank no longer sells channels, so an unpaid order is never paid again.
        if (original.orderId != null) {
            Logger.warn("Stopped retrying a transfer to spending: transfers are unavailable", context = TAG)
            showSheet(Sheet.TransferUnavailable)
            return Result.failure(
                IllegalStateException(context.getString(R.string.lightning__transfer_unavailable__nav_title))
            )
        }
        // Nothing pays a Paykit request again while Paykit is off.
        if (original.requestId != null) return Result.failure(PaykitRequestRetryUnavailableError())
        val recheckBeforeSubmission = runSuspendCatching { paykitSavingsRetry.submissionCheck(original) }
            .getOrElse { return Result.failure(it) }
        var isMovingToSpark = false
        val result = try {
            lightningRepo.retryOriginalOnchainSend(
                original.attemptId,
                original.walletId,
                feeRateSatsPerVByte,
                recheckBeforeSubmission = {
                    recheckBeforeSubmission()
                    // It moves money from Savings to Spark, as when it was sent first, and goes out right after this.
                    if (original.isSparkFunding) {
                        isMovingToSpark = true
                        walletRepo.beginSparkMove()
                    }
                },
                approvePrepared = { receipt ->
                    val fee = requireNotNull(receipt.miningFeeSats)
                    check(fee <= Long.MAX_VALUE.toULong())
                    val feeInUsd = currencyRepo.convertSatsToFiat(fee.toLong(), USD).getOrNull()
                    val warnings = buildList {
                        if (fee > original.amountSats / 2uL) add(SanityWarning.FEE_OVER_HALF_VALUE)
                        if (feeInUsd != null && feeInUsd.value > BigDecimal(TEN_USD)) add(SanityWarning.FEE_OVER_10_USD)
                    }
                    approvePrepared(receipt, warnings)
                },
            ) { attempt ->
                check(
                    attempt.attemptId == original.attemptId && attempt.requestId == original.requestId &&
                        attempt.orderId == original.orderId && attempt.payerIdentity == original.payerIdentity
                )
                // Read right before dispatch: a Spark exit's funding is paid again only while the exit still asks for
                // it.
                sparkExitRepo.authorizePayAgain(attempt)
                paykitSavingsRetry.authorize(attempt)
            }
        } finally {
            if (isMovingToSpark) walletRepo.endSparkMove()
        }
        if (result.getOrNull() is OnchainSendOutcome.Accepted) {
            runSuspendCatching {
                val winner = lightningRepo.currentOnchainSendAttempt() ?: return@runSuspendCatching
                lightningRepo.completeAcceptedOrdinaryFollowup(requireNotNull(winner.txid))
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
                if (current.transferContext == null) return@runSuspendCatching
                val orderId = current.orderId ?: return@runSuspendCatching
                hideSheet()
                mainScreenEffect(MainScreenEffect.Navigate(Routes.ChannelDetail(orderId)))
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
                    amount = attempt.amountSats.toLong(),
                    observeResolution = false,
                    isOnchain = true,
                    walletId = attempt.walletId,
                    refusalReason = attempt.refusalReason,
                )
            )
        )
    }

    private fun showUnresolvedOnchainSend(
        session: Long,
        txid: String?,
        amount: ULong,
        requestId: PaykitPaymentRequestId? = null,
        refusalReason: String? = null,
    ) {
        if (isSendReplaced(session)) return notifySendUnresolved(refusalReason)
        setSendEffect(
            SendEffect.NavigateToPending(
                paymentHash = txid ?: requestId?.paymentRequestId.orEmpty(),
                amount = amount.toLong(),
                observeResolution = false,
                isOnchain = true,
                refusalReason = refusalReason,
            )
        )
    }

    private suspend fun proceedWithLightningPayment(
        send: SendUiState,
        amount: ULong,
        session: Long,
    ) {
        val decodedInvoice = requireNotNull(send.decodedInvoice)
        val codeAddress = send.address.takeIf { send.unifiedInvoice() != null }
        val paymentAmount = if (decodedInvoice.amountSatoshis > 0uL) null else amount
        val displayAmountSats = decodedInvoice.amountSatoshis.takeIf { it > 0uL } ?: amount
        var createdMetadataPaymentId: String? = null
        val paymentHash = decodedInvoice.paymentHash.toHex()
        // Paying again an invoice already paid this session shows its success again, so the swipe ends.
        val wasPaidBefore = synchronized(processedPaymentsLock) { paymentHash in processedPayments }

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
        failedByEvent[paymentHash] = false
        val attempt = LightningAttempt().also { lightningAttempts[paymentHash] = it }
        val result = try {
            // Asked again once the node is ready, as savings can have begun to pay the code since the swipe.
            sendLightning(decodedInvoice.bolt11, attempt, paymentAmount) {
                codeAddress == null || !isBeingPaidFromSavings(codeAddress)
            }
        } finally {
            attempt.isAwaited = false
        }
        // An event that came by now was left to this attempt.
        val isFailureUntold = attempt.failure != null
        // The payment's own event tells its success only while Send is open.
        val mayBeUntold = wasPaidBefore || isSendReplaced(session) && currentSheet.value !is Sheet.Send
        result.onSuccess { actualPaymentHash ->
            Logger.info("Lightning send result payment hash: $actualPaymentHash", context = TAG)
            // Its own event may have come before, or not at all.
            failedByEvent.remove(paymentHash, false)
            // A repeat sends nothing, so it shows what the earlier payment sent, also when its amount was typed.
            val sentSats = if (wasPaidBefore) earlierLightningSend(actualPaymentHash)?.value else null
            // Only Spark may know the earlier payment yet. An invoice with an amount is always paid at its own.
            val toldSats = paymentAmount?.let { lightningRepo.toldSparkSats(actualPaymentHash) }
            onSendSuccess(
                NewTransactionSheetDetails(
                    type = NewTransactionSheetType.LIGHTNING,
                    direction = NewTransactionSheetDirection.SENT,
                    paymentHashOrTxId = actualPaymentHash,
                    sats = (sentSats ?: toldSats ?: displayAmountSats).toLong(),
                ),
                allowDuplicateHash = mayBeUntold,
                isReplaced = isSendReplaced(session),
            )
            lnurlComment?.let { activityRepo.setLightningMessageIfEmpty(paymentHash, it) }
        }.onFailure { error ->
            if (error is PaymentPendingException) {
                val pendingHash = error.paymentHash
                Logger.info("Lightning payment pending", context = TAG)
                if (isFailureUntold) failedByEvent[paymentHash] = false
                pendingPaymentRepo.track(pendingHash)
                attempt.failure?.let { unconfirmedFailures[pendingHash] = it }
                // A repeat of a pending payment shows what that payment sends, also when its amount was typed.
                val pendingSats = earlierLightningSendSats(pendingHash) ?: displayAmountSats
                val isReplaced = isSendReplaced(session)
                if (!isReplaced) setSendEffect(SendEffect.NavigateToPending(pendingHash, pendingSats.toLong()))
                lnurlComment?.let { activityRepo.setLightningMessageIfEmpty(paymentHash, it) }
                val settled = resolveSettledPendingSend(pendingHash)
                if (isReplaced) notifyReplacedPendingSend(pendingHash, pendingSats, settled, mayBeUntold)
                return@onFailure
            }
            // One that never went out has no event, so the next failure of its invoice is another payment's.
            if (error !is LightningPaymentFailedError) failedByEvent.remove(paymentHash, false)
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
            if (error is PaymentAbortedBeforeSend) {
                showHeldBackCodePayment(session)
            } else if (!isSendReplaced(session)) {
                setSendEffect(SendEffect.NavigateToError(failure))
            } else if (error !is LightningPaymentFailedError || isFailureUntold) {
                // The event of a payment that failed on its way tells it, unless it was left to this attempt.
                notifyPaymentFailed(failure.message)
            }
            // An earlier attempt can still be noted as pending, as the event of its end was left to this one.
            if (pendingPaymentRepo.isPending(paymentHash)) {
                attempt.failure?.let { unconfirmedFailures[paymentHash] = it }
                resolveSettledPendingSend(paymentHash)
            }
        }
    }

    private fun notifyReplacedPendingSend(
        paymentHash: String,
        sats: ULong,
        settled: PendingPaymentResolution?,
        mayBeUntold: Boolean,
    ) {
        when (settled) {
            is PendingPaymentResolution.Success -> onSendSuccess(
                NewTransactionSheetDetails(
                    type = NewTransactionSheetType.LIGHTNING,
                    direction = NewTransactionSheetDirection.SENT,
                    paymentHashOrTxId = paymentHash,
                    sats = sats.toLong(),
                ),
                allowDuplicateHash = mayBeUntold,
                isReplaced = true,
            )

            is PendingPaymentResolution.Failure ->
                if (failedByEvent[paymentHash] != true) notifyPendingPaymentFailed()

            null -> if (pendingPaymentRepo.isPending(paymentHash)) {
                notifySendPending(context.getString(R.string.wallet__send_pending__description))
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

    private suspend fun lightningRepeat(): LightningRepeat? {
        val state = _sendUiState.value
        if (state.payMethod != SendMethod.LIGHTNING || state.lnurl is LnurlParams.LnurlPay) return null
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

    /** Whether the invoice has a Lightning payment that went through or still can: null when that can't be told. */
    private suspend fun LightningInvoice.wasSentBefore(): Boolean? = earlierSend().map { it != null }.getOrNull()

    /**
     * The Lightning payment of the invoice that went through or still can. Fails when that can't be told, also within
     * [EARLIER_SEND_TIMEOUT]. For a hardware wallet that pays, [forHardware], one that QuickPay still has open is
     * pending too, and so is one that the node was given and can't tell the end of, unless its last one failed, one
     * that began on a rail after it answered, and one kept of Spark while Spark doesn't answer.
     */
    private suspend fun LightningInvoice.earlierSend(forHardware: Boolean = false): Result<EarlierSend?> {
        val hash = paymentHash.toHex()
        val sparkMark = lightningRepo.sparkSendMark()
        // Left behind at the limit, as the node's list can't be stopped while it is read.
        val asked = viewModelScope.async(bgDispatcher) { askEarlierSend(asksQuickPay = forHardware) }
        val told = try {
            withTimeoutOrNull(EARLIER_SEND_TIMEOUT) { asked.await() }
                ?: Result.failure(AppError("Earlier send of an invoice not found out in time"))
        } finally {
            asked.cancel()
        }
        if (told.getOrNull() != null) return told
        // The kept ones are read first, as a payment can begin while they are.
        val isOpen = forHardware && (
            told.isFailure && lightningRepo.isKeptSparkSendOpen(hash) ||
                lightningRepo.isNodeSendOpen(hash) || lightningRepo.hasSparkSendSince(sparkMark, hash)
            )
        // It can go through, or be found pending, while it is looked for.
        val known = recordedSend(hash) ?: EarlierSend.Pending(hash).takeIf { isOpen }
        return known?.let { Result.success(it) } ?: told
    }

    /** The payment of the invoice with [paymentHash] by what the app itself recorded since it started. */
    private fun recordedSend(paymentHash: String): EarlierSend? = when {
        synchronized(processedPaymentsLock) { paymentHash in processedPayments } -> EarlierSend.Paid(paymentHash)
        lightningRepo.isToldPaidBySpark(paymentHash) -> EarlierSend.Paid(paymentHash)
        pendingPaymentRepo.isPending(paymentHash) -> EarlierSend.Pending(paymentHash)
        else -> null
    }

    /** What the app knows itself comes first, as the rails can take too long to tell. */
    private suspend fun LightningInvoice.askEarlierSend(asksQuickPay: Boolean): Result<EarlierSend?> {
        val hash = paymentHash.toHex()
        recordedSend(hash)?.let { return Result.success(it) }
        val activity = activityRepo.getActivity(hash)
        val sent = (activity.getOrNull() as? Activity.Lightning)?.v1?.takeIf { it.txType == PaymentType.SENT }
        when (sent?.status) {
            PaymentState.SUCCEEDED -> return Result.success(EarlierSend.Paid(hash))
            PaymentState.PENDING -> return Result.success(EarlierSend.Pending(hash))
            PaymentState.FAILED, null -> Unit
        }
        if (asksQuickPay) {
            val isOpen = runSuspendCatching { hasOpenQuickPay() }
                .onFailure { Logger.warn("Failed to look for an open QuickPay of an invoice", it, context = TAG) }
            if (isOpen.getOrDefault(false)) return Result.success(EarlierSend.Pending(hash))
        }
        return lightningRepo.earlierSend(bolt11, hash).mapCatching { it ?: activity.map { null }.getOrThrow() }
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
    private suspend fun resolveSettledPendingSend(paymentHash: String): PendingPaymentResolution? {
        val event = lightningRepo.settledSparkSendEvent(paymentHash) ?: return null
        if (!pendingPaymentRepo.isPending(paymentHash)) return null
        val resolution = when (event) {
            is Event.PaymentSuccessful if event.paymentHash == paymentHash ->
                // The send screen may have moved on to another payment meanwhile, so only this send's contact counts.
                PendingPaymentResolution.Success(paymentHash, amountWithFeeSats = null)
                    .also { failedByEvent.remove(paymentHash, false) }

            is Event.PaymentFailed if event.paymentHash == paymentHash ->
                PendingPaymentResolution.Failure(
                    paymentHash = paymentHash,
                    reason = event.reason ?: lightningAttempts[paymentHash]?.failure?.reason,
                )

            else -> return null
        }
        pendingPaymentRepo.resolve(resolution)
        return resolution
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

    private fun getLnurlInvoiceFetchErrorMessage(error: Throwable): String = when (error) {
        is LnurlPayInvoiceMismatchError -> context.getString(R.string.wallet__payment_request_mismatch)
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
        onBroadcast: suspend (Txid) -> Unit = {},
        approvedMiningFeeSats: ULong? = null,
        reviewHigherFee: (suspend (OnchainPreparedReceipt) -> Unit)? = null,
        recheckBeforeSubmission: suspend () -> Unit = {},
    ): Result<OnchainSendOutcome> = lightningRepo.sendOnChain(
        address = send.address,
        sats = amount,
        speed = send.speed,
        utxosToSpend = send.selectedUtxos,
        feeRates = send.feeRates,
        isMaxAmount = send.payMethod == SendMethod.ONCHAIN && send.isMaxAmount,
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
        attempt: LightningAttempt,
        amount: ULong? = null,
        paymentDeadlineAt: Instant? = null,
        rechecksAtSubmission: Boolean = false,
        onBeforeSend: suspend () -> Boolean,
    ): Result<PaymentId> {
        val sent = if (rechecksAtSubmission) {
            lightningRepo.payInvoiceRecheckedAtSubmission(
                bolt11,
                amount,
                paymentDeadlineAt,
                onBeforeSend = { onBeforeSend() },
            )
        } else {
            lightningRepo.payInvoice(bolt11, amount, paymentDeadlineAt, onBeforeSend)
        }
        return sent.onSuccess { hash ->
            fun outcome(event: Event): Result<PaymentId>? = when (event) {
                is Event.PaymentSuccessful if event.paymentHash == hash -> Result.success(hash)
                // One that is looked up has no reason, but the event that came before has.
                is Event.PaymentFailed if event.paymentHash == hash -> Result.failure(
                    LightningPaymentFailedError(event.reason ?: attempt.failure?.reason, paymentRequest = bolt11)
                )

                else -> null
            }
            // The node can fail to confirm one that came before the watch, so that one is looked up too.
            val includesFailure = attempt.failure != null
            // Wait until matching payment event is received (with timeout for hold invoices)
            val result = coroutineScope {
                fun watch(updates: Flow<NodeEventUpdate>) = async(start = CoroutineStart.UNDISPATCHED) {
                    updates.watchUntil(LightningRepo.SEND_LN_TIMEOUT) { update ->
                        // A failure can be an earlier attempt's, after which this one can still go through.
                        outcome(update.event)
                            ?.takeIf { it.isSuccess || !lightningRepo.canStillPay(hash, update.isOfSpark) }
                            ?.let { WatchResult.Complete(it) }
                            ?: WatchResult.Continue()
                    }
                }
                val told = watch(lightningRepo.nodeEventUpdates)
                // A failure told before that is left to the attempt, by now or once it is handled.
                val left = watch(attempt.failureUpdate.filterNotNull())
                // A node failure comes with its reason in the watched event, which the payment list does not carry.
                val lookUp = async {
                    lightningRepo.settledSparkSendEvent(hash, includeNodeFailure = includesFailure)?.let(::outcome)
                }
                // The first that says how it ended, so nothing has to look it up any more.
                listOf(told, left, lookUp).map { flow { emit(it.await()) } }.merge()
                    .firstOrNull { it != null }
                    .also { coroutineContext.cancelChildren() }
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
     * Makes the QuickPay request [failedId] one of its own again, which gets a new payment. False when it isn't the
     * current one any more, as once it was tried again.
     */
    fun retryQuickPay(failedId: String?): Boolean {
        val failed = _quickPayData.value?.takeIf { it.id == failedId } ?: return false
        return _quickPayData.compareAndSet(failed, failed.copy(id = UUID.randomUUID().toString()))
    }

    /**
     * Starts an empty send for the Send sheet on screen. The same sheet built anew with its activity, as after a change
     * of the font size, keeps the send it shows. False when no send can start now.
     */
    suspend fun beginSend(hardwareWalletId: String?): Boolean {
        val sheet = currentSheet.value
        if (sheet != null && sheet === begunSendSheet) return true
        if (!resetSendState(hardwareWalletId = hardwareWalletId)) return false
        begunSendSheet = sheet
        return true
    }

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

    /** Records whether the Send sheet shows its payment as sent, pending or failed: no backup waits for it then. */
    fun onPaymentResultShown(isShown: Boolean) = isPaymentResultShown.update { isShown }

    /**
     * Starts the approval as the payer releases the swipe, before its animation ends, so a sync landing meanwhile does
     * not change the amount or fee on screen. Refuses it if one, or a switch of the balance, is already changing them,
     * or if anything the swipe approves is another than [shown] had when the payer swiped.
     */
    fun onSendSwipeRelease(shown: SendUiState): Boolean {
        val state = _sendUiState.value
        if (state.session != shown.session || state.session != sendSession || !state.canSwipeToPay()) return false
        // A switched balance has no fee until its switch is done.
        if (fundingSourceSwitch == sendSession || state.differsFrom(shown)) return false
        speedAndFeeJob?.cancel()
        onSendApprovalChange(true)
        return true
    }

    private fun isSendApprovedOrPending() = isSendApprovalPending.value || isSendSwipeRunning.value

    /** Whether the payment is being approved or already on its way, so no other balance can pay it. */
    private fun keepsFundingSource() = isSendApprovalPending.value || isContactPaymentUnderWay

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
        refreshOnchainSendIfNeeded { dropAutoSelectedCoins() }
    }

    /** Coins picked automatically before a sync may be gone after it, so they are picked again. The user's stay. */
    private suspend fun dropAutoSelectedCoins() {
        if (!settingsStore.data.first().coinSelectAuto) return
        _sendUiState.update { if (it.hardwareWalletId == null) it.copy(selectedUtxos = null) else it }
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
        val job = viewModelScope.launch(bgDispatcher, start = CoroutineStart.LAZY) {
            if (generation == sendStateGeneration) loadFeeRates()
            if (generation == sendStateGeneration) refresh()
        }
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
        val isFixedAmount = state.isPaymentRequest
        if (state.amount == 0uL || state.address.isEmpty()) return

        val max = lightningRepo.estimateMaxSendOnchain(
            address = state.address,
            speed = state.speed,
            feeRates = state.feeRates,
        ).getOrNull()?.takeIf { it > 0uL }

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
        toast(
            type = Toast.ToastType.ERROR,
            title = context.getString(R.string.other__pay_insufficient_savings),
            description = context.getString(R.string.other__pay_insufficient_savings_amount_description)
                .replace("{amount}", formatMoneyValue(state.amount.safe() - max.safe())),
            testTag = "InsufficientSavingsToast",
        )
    }

    private fun SendUiState.differsFrom(shown: SendUiState) = swipeTerms() != shown.swipeTerms() ||
        payMethod == SendMethod.LIGHTNING && lightningFeeSats != shown.lightningFeeSats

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

        val quote = contactSavingsQuote(currentState)
        requireCurrentPaymentPreparation(walletGeneration)
        val coins = quote?.coins
        if (selectedSpeedOnly) {
            val fee = if (quote != null) {
                quote.feeSats.toLong()
            } else if (currentState.feeRates?.getSatsPerVByteFor(currentState.speed) != 0u) {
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
                    coins = coins?.toImmutableList(),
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

        val estimates = coroutineScope {
            speeds.map { speed ->
                async {
                    val rate = FeeRate.fromSpeed(speed)
                    val fee = if (quote != null && speed == currentState.speed) {
                        quote.feeSats.toLong()
                    } else if (currentState.feeRates?.getSatsPerVByteFor(speed) != 0u) {
                        getFeeEstimate(speed, walletGeneration)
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

        updateOnchainFeeUi {
            OnchainFeeUi(
                rate = rate,
                sats = estimates[rate]?.takeIf { sats -> sats > 0 },
                coins = coins?.toImmutableList(),
                estimates = estimates.toImmutableMap(),
                isLoading = false,
            )
        }
    }

    /**
     * The fee of a contact's payment from Savings and the coins it is for, which then pay it: coin selection can pick
     * others the next time, for another fee. Null for any other payment, coins the user picked and a send of
     * everything.
     */
    private suspend fun contactSavingsQuote(state: SendUiState): PaykitSavingsFee.Quote? {
        val isFromSavings = state.payMethod == SendMethod.ONCHAIN && state.hardwareWalletId == null
        val isDrain = state.isMaxAmount && !state.isPaymentRequest
        if (activeContactPayment == null || !isFromSavings || state.paykitUsesUsdt) return null
        if (isDrain || state.selectedUtxos != null || state.amount == 0uL || state.address.isEmpty()) return null
        val rate = state.feeRates?.getSatsPerVByteFor(state.speed)?.takeIf { it > 0u } ?: return null
        return PaykitSavingsFee.quote(lightningRepo, state.amount, rate.toULong(), state.address)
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
        // Spending pays the on-chain endpoint then, so its fee is that quote's.
        if (currentState.spendingOnchain != null) return
        val decodedInvoice = currentState.decodedInvoice ?: return

        val feeResult = if (decodedInvoice.amountSatoshis > 0uL) {
            lightningRepo.estimateRoutingFees(decodedInvoice.bolt11)
        } else {
            lightningRepo.estimateRoutingFeesForAmount(decodedInvoice.bolt11, currentState.amount)
        }

        requireCurrentPaymentPreparation(walletGeneration)
        feeResult.onSuccess { fee ->
            _sendUiState.update {
                if (generation != sendStateGeneration || it.spendingOnchain != null) return@update it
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
            lightningRepo.estimateSendAllFee(currentState.address, speed ?: currentState.speed, currentState.feeRates)
                .also { requireCurrentPaymentPreparation(walletGeneration) }
                .getOrNull()
        } else {
            null
        }
        if (drainFee != null) return drainFee.toLong()
        return lightningRepo.calculateTotalFee(
            amountSats = currentState.onchainAmount,
            address = currentState.address,
            speed = speed ?: currentState.speed,
            utxosToSpend = currentState.selectedUtxos,
            feeRates = currentState.feeRates,
        ).also { requireCurrentPaymentPreparation(walletGeneration) }.getOrDefault(0u).toLong()
    }

    /** Send is closed or opened anew, and what it told of its code goes with it. */
    private fun endSendVisit() {
        sendVisit++
        _sendUiState.update { it.copy(refusedByEarlierSend = null) }
    }

    private fun endSendSession() {
        endFundingSourceWait()
        _payAgainPrompt.update { null }
        payAgain.update { null }
        sendSessions.update { it + 1 }
        contactQuoteJob?.cancel()
        // One of the new session can have begun already.
        feeRatesLoad?.let { (session, load) -> if (session != sendSession) load.cancel() }
        refreshSendSwipeRunning()
        usdtPayment?.let { (attemptId, _) ->
            // Its screen showed what the transfer says, which can end before Paykit asks for it.
            when (sentUsdtTransfer()?.status) {
                UsdtTransferStatus.CONFIRMED -> pendingPaymentRepo.showedEnd(attemptId, isPaid = true)
                UsdtTransferStatus.FAILED, UsdtTransferStatus.REPLACED, UsdtTransferStatus.BRIDGE_REFUNDED ->
                    pendingPaymentRepo.showedEnd(attemptId, isPaid = false)

                else -> Unit
            }
        }
        usdtPayment = null
        pendingPaymentRepo.leaveScreen().forEach { isPaid ->
            if (isPaid) notifyPendingPaymentSucceeded("send $sendSession") else notifyPendingPaymentFailed()
        }
    }

    /** The transfer of the USDT payment this send made, once there is one. */
    private fun sentUsdtTransfer() = usdtPayment?.let { (_, transferId) ->
        usdtRepo.state.value.transfers.firstOrNull { it.id == transferId }
    }

    /**
     * Empties Send for the next payment. With [onlyIf] it only ends the last one: while that still holds, without
     * loading rates, and a payment being prepared goes on.
     */
    suspend fun resetSendState(
        hardwareWalletId: String? = activeHardwareWalletId,
        walletGeneration: Long? = connectionRecovery.currentGeneration(),
        payment: ContactPaymentContext? = null,
        selectedTags: ImmutableList<String> = persistentListOf(),
        onlyIf: (() -> Boolean)? = null,
    ): Boolean {
        val request = payment?.request
        if (!canPrepareSend(walletGeneration)) return false
        val speed = settingsStore.data.first().defaultTransactionSpeed
        if (!canPrepareSend(walletGeneration)) return false
        // A hardware wallet's own Send opens on what that wallet can spend at these rates. Any other opens while they
        // load.
        if (hardwareWalletId != null && onlyIf == null) blocktankRepo.refreshInfo()
        val rates = if (hardwareWalletId != null) knownFeeRates() else null
        val hardwareAvailableSats = hardwareWalletId?.let { hardwareEstimatedAvailable(it, speed, rates) } ?: 0uL
        if (!canPrepareSend(walletGeneration)) return false
        // Nothing suspends from here on, so no payment opened meanwhile is emptied.
        if (onlyIf?.invoke() == false) return false
        if (payment == null && onlyIf == null) dropPaymentPreparation()
        sendStateGeneration++
        endSendSession()
        cancelPreparedFeeReview()
        // A payment still running for the send this replaces must not block the next, as in hideSheet.
        releaseDismissedPaymentSubmission()
        addressValidationJob?.cancel()
        paykitAmountConversion = PaykitAmountConversion()
        activeContactPayment = null
        isContactPaymentReviewed = false
        isContactPaymentUnderWay = false
        resetQuickPay()
        _sendUiState.update {
            SendUiState(
                session = sendSession,
                speed = speed,
                feeRates = rates,
                onchainFeeUi = OnchainFeeUi(rate = FeeRate.fromSpeed(speed)),
                hardwareWalletId = hardwareWalletId,
                hardwareWalletName = hardwareWalletId?.let { walletId ->
                    hwWalletRepo.wallets.value.find { it.id == walletId }?.name
                },
                hardwareAvailableSats = hardwareAvailableSats,
                selectedTags = selectedTags,
                isPaymentRequest = request != null,
                isMerchantPaymentRequest = request?.isMerchantRequest == true,
                paymentRequestNote = request?.note?.takeIf { note -> note.isNotEmpty() },
                requestWarnings = payment?.warnings.orEmpty().toImmutableList(),
                contactPaymentProfile = payment?.let { to -> contactProfile(to.publicKey) },
                contactPaymentId = payment?.id,
                isInitialSubscriptionPayment = payment?.isFirstPayment == true,
                initialSubscriptionPaymentAutoStartPending = payment?.isFirstPayment == true,
            )
        }
        if (hardwareWalletId == null) startFeeRatesLoad()
        return true
    }

    private fun knownFeeRates(): FeeRates? = blocktankRepo.blocktankState.value.info?.onchain?.feeRates

    /** Loads the current fee rates once for each send, from its start. Only a price that needs them waits for it. */
    @Synchronized
    private fun startFeeRatesLoad(session: Long = sendSession): Job {
        feeRatesLoad?.let { (loadSession, load) ->
            if (loadSession >= session) return load
            load.cancel()
        }
        return viewModelScope.launch { blocktankRepo.refreshInfo() }.also { feeRatesLoad = session to it }
    }

    /**
     * Waits for the fee rates of this send before the first on-chain price needs them. Its state has none until then,
     * so the ones from before never price a payment meanwhile. A failed load leaves those.
     */
    private suspend fun loadFeeRates(session: Long = sendSession) {
        if (_sendUiState.value.feeRates != null) return
        val load = startFeeRatesLoad(session)
        whileSendLasts(session) { load.join() }
        _sendUiState.update { if (it.session == session) it.copy(feeRates = knownFeeRates()) else it }
    }

    fun contactProfile(publicKey: String): PubkyProfile = namedContact(publicKey) ?: PubkyProfile.placeholder(publicKey)

    internal fun namedContact(publicKey: String): PubkyProfile? =
        pubkyRepo.namedContacts.value.firstOrNull { PubkyPublicKeyFormat.matches(it.publicKey, publicKey) }

    /** Runs [prepare] to its end as the one preparation there is, so another payment taking Send over ends it. */
    private suspend fun prepareReview(prepare: suspend () -> Unit) {
        paymentRequestJob?.cancel()
        val job = viewModelScope.launch { prepare() }
        paymentRequestJob = job
        job.join()
    }

    /** Another payment takes Send over, so a request or contact still being prepared must not write over it. */
    private fun dropPaymentPreparation() {
        paymentRequestJob?.cancel()
        _currentSheet.update { if (it is Sheet.Send) it.copy(request = null, isPreparing = false) else it }
    }

    private suspend fun requireCurrentPaymentPreparation(walletGeneration: Long?) {
        currentCoroutineContext().ensureActive()
        if (!canPrepareSend(walletGeneration)) throw CancellationException("Payment preparation owner changed")
    }

    private suspend fun actIfCurrent(walletGeneration: Long?, act: suspend () -> Unit): Boolean {
        if (!canPrepareSend(walletGeneration)) return false
        act()
        return true
    }

    // Without a suspend, so nothing changes between it and the sheet it guards: a stale scan never cancels the
    // transition of a newer sheet.
    private fun isScanCurrent(walletGeneration: Long?) = connectionRecovery.isCurrentGeneration(walletGeneration)

    private suspend fun canPrepareSend(walletGeneration: Long?): Boolean {
        val generation = sendStateGeneration
        return isWalletReadyForSend(walletGeneration) && generation == sendStateGeneration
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

    // On Main, as for scan admission and presentation. Closing the receipt must not revive an older scan.
    private fun updateTransactionSheet(details: NewTransactionSheetDetails) {
        timedSheetManager.cancelPendingCheck()
        val presenting = details != NewTransactionSheetDetails.EMPTY
        if (presenting) receiptVisit++
        _transactionSheet.update { details }
        if (presenting) _contactScan.getAndUpdate { null }?.cancel()
    }

    fun hideNewTransactionSheet() {
        _transactionSheet.update { NewTransactionSheetDetails.EMPTY }
    }

    fun consumePaymentReceivedInBackground() = viewModelScope.launch(bgDispatcher) {
        val generation = connectionRecovery.currentGeneration() ?: return@launch
        val details = cacheStore.data.first().backgroundReceive ?: return@launch
        cacheStore.clearBackgroundReceive()
        showTransactionSheet(details) { connectionRecovery.isCurrentGeneration(generation) }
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

    private fun beginSheetVisit() {
        sheetVisit++
        _contactScan.value?.cancel()
    }

    fun showSheet(sheetType: Sheet, canPresent: suspend () -> Boolean = { true }) {
        val previousJob = sheetTransitionJob
        transitionSheet = sheetType
        val nextJob = viewModelScope.launch(start = CoroutineStart.LAZY) {
            if (!canPresent()) return@launch
            beginSheetVisit()
            timedSheetManager.cancelPendingCheck()
            val replacedReceive = receiveSheetContext?.takeIf { _currentSheet.value === it.sheet }
            receiveSheetContext = null
            if (_currentSheet.value != null && !continuesSubscription(sheetType)) {
                val replacesTimedSheet = _currentSheet.value is Sheet.TimedSheet
                if (_currentSheet.value is Sheet.Send) {
                    endSendVisit()
                    // A send that starts anew has ended the one before it already.
                    if (sheetType !is Sheet.Send) endSendSession()
                }
                _currentSheet.update { null }
                if (replacesTimedSheet) dismissTimedSheet()
                delay(SCREEN_TRANSITION_DELAY)
            }
            if (!canPresent()) return@launch
            receiveSheetContext = (sheetType as? Sheet.Receive)?.let { newReceiveSheetContext(it, replacedReceive) }
            if (!canPresent()) return@launch
            // A stale amount above inbound liquidity would hide the Auto tab until the receive state refreshes
            if (sheetType is Sheet.Receive) walletRepo.setBip21AmountSats(null)
            _currentSheet.update { sheetType }
        }
        sheetTransitionJob = nextJob
        nextJob.invokeOnCompletion {
            if (sheetTransitionJob === nextJob) {
                sheetTransitionJob = null
                transitionSheet = null
            }
        }
        previousJob?.cancel()
        nextJob.start()
    }

    /** The first payment of a subscription goes on where the user swiped, with the same review on screen. */
    private fun continuesSubscription(sheet: Sheet) =
        sheet is Sheet.Send && sheet.isFirstPayment && _currentSheet.value is Sheet.Subscription

    private fun isPubkyAuthSheetShownOrPending() = _currentSheet.value is Sheet.PubkyAuth ||
        (sheetTransitionJob?.isActive == true && transitionSheet is Sheet.PubkyAuth)

    private fun isSendSheetShownOrPending() = _currentSheet.value is Sheet.Send ||
        (sheetTransitionJob?.isActive == true && transitionSheet is Sheet.Send)
    fun hideSheet() = hideSheet(shouldFlushDeferredScan = true)

    private fun hideSheet(shouldFlushDeferredScan: Boolean) {
        if (_currentSheet.value is Sheet.Send) {
            // A read still preparing belongs to this Send visit: it must not reopen a sheet or reach QuickPay.
            // A scan that closes Send itself keeps running, and no later visit may cancel it.
            if (isRunningScan.get() != true) cancelSendVisitScan() else sendVisitScanJob = null
            cancelAddressValidation()
            hasLeftSendRecipient = true
            endSendVisit()
            sendStateGeneration++
            // A closed send is over: a swap failing for it later gives no contact back to whatever comes next.
            endSendSession()
            begunSendSheet = null
            cancelPreparedFeeReview()
            activeContactPayment = null
            isContactPaymentUnderWay = false
            paymentRequestJob?.cancel()
            // A payment still running for the dismissed send, like a slow swap commit, must not block the next.
            releaseDismissedPaymentSubmission()
            resetQuickPay()
            quickPayRepo.detachAll()
        }
        scanResultHandler = null
        receiveSheetContext = null
        sheetTransitionJob?.cancel()
        sheetTransitionJob = null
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
        showQueuedPairingCodeSheet()
        if (shouldFlushDeferredScan) flushDeferredScan()
    }

    // endregion

    // region Toasts
    // Hidden at display time, not enqueue time, so a toast raised together with a dev mode change follows the new state
    val currentToast: StateFlow<Toast?> = combine(toastManager.currentToast, areToastsDisabled) { toast, disabled ->
        toast.takeUnless { disabled }
    }.stateIn(viewModelScope, SharingStarted.Eagerly, null)

    private val shownToast = MutableStateFlow<Toast?>(null)

    /** The screen shows [toast] now, which it can do later than the queue, or never. */
    fun onToastShown(toast: Toast) = shownToast.update { toast }

    fun toast(
        type: Toast.ToastType,
        title: String,
        description: String? = null,
        autoHide: Boolean = true,
        visibilityTime: Long = Toast.VISIBILITY_TIME_DEFAULT,
        testTag: String? = null,
        replaceKey: String? = null,
        interruptible: Boolean = true,
        earlierPayment: Toast.EarlierPayment? = null,
    ) {
        toast(
            Toast(
                type = type,
                title = title,
                description = description,
                autoHide = autoHide,
                visibilityTime = visibilityTime,
                testTag = testTag,
                replaceKey = replaceKey,
                interruptible = interruptible,
                earlierPayment = earlierPayment,
            )
        )
    }

    fun toast(error: Throwable) {
        if (error.isHwUserCancellation()) return
        error.pausedToast(context)?.let { return toast(it) }
        val description = error.toastDescription(context)?.takeIf { it.isNotBlank() }
            ?: context.getString(R.string.common__error_body)
        toast(
            type = Toast.ToastType.ERROR,
            title = context.getString(R.string.common__error),
            description = description,
        )
    }

    fun toast(toast: Toast) {
        // Whichever call was refused, the card that offers to go on here shows now, not with the next feed read.
        if (toast.testTag == PAUSED_TOAST) paykitWalletService.onPauseTold()
        toastManager.enqueue(toast)
    }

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
        val session = swipedSend?.session ?: sendSession
        viewModelScope.launch {
            _sendUiState.update {
                if (it.session != session) return@update it
                it.copy(
                    showSanityWarningDialog = null,
                    confirmedWarnings = (it.confirmedWarnings + warning).toImmutableList()
                )
            }
        }
        // The warning asked about the send that was swiped, so that one stays approved.
        onSwipeToPay(session, approved = swipedSend)
    }

    private fun onDismissAmountWarning() {
        _sendUiState.update {
            it.copy(showSanityWarningDialog = null)
        }
    }

    private fun onConfirmPay() {
        Logger.debug("Payment checks confirmed, proceeding…", context = TAG)
        val session = swipedSend?.session ?: sendSession
        // The PIN or biometrics were for the send that was swiped, once its warnings were accepted.
        val isReviewChanged = _sendUiState.value.differsFromSwiped()
        if (isSwipeUnchecked || isSwipeOfEarlierSend() || isReviewChanged) {
            _sendUiState.update { it.copy(shouldConfirmPay = false) }
            if (isReviewChanged) logReviewChanged()
            setSendEffect(SendEffect.ReviewAgain)
            return
        }
        preparedFeeReview?.let { review ->
            _sendUiState.update { it.copy(shouldConfirmPay = false) }
            // Only the confirmation of a swipe made on the prepared fee approves it.
            if (review.isSwiped) review.answer.complete(true)
            return
        }
        val isPaymentSubmitting = paymentSubmission.get() != null
        if (isPaymentSubmitting || !_sendUiState.value.isHardwareReviewReady) {
            _sendUiState.update { it.copy(shouldConfirmPay = false) }
            // The payment of an earlier send still goes out, so this one can be swiped again.
            if (isPaymentSubmitting && !isSendSwipeRunning.value) setSendEffect(SendEffect.ReviewAgain)
            return
        }

        if (_sendUiState.value.hardwareWalletId != null) {
            _sendUiState.update { it.copy(shouldConfirmPay = false) }
            setSendEffect(SendEffect.NavigateToHardwareSign(session))
            return
        }
        val submission = PaymentSubmission(endsWithSend = true).also(paymentSubmission::set)
        // Only an on-chain send: a failed Lightning one can be retried from Savings in the same session
        if (_sendUiState.value.payMethod == SendMethod.ONCHAIN) confirmedSendSession = session
        viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
            val finishSubmission = beginPaymentSubmission()
            try {
                _sendUiState.update { it.copy(shouldConfirmPay = false) }
                whileSendSwipeRuns(session) { proceedWithPayment() }
            } finally {
                finishSubmission()
                paymentSubmission.compareAndSet(submission, null)
            }
        }
    }

    private fun releaseDismissedPaymentSubmission() {
        paymentSubmission.updateAndGet { submission -> submission?.takeUnless { it.endsWithSend } }
    }

    fun beginHardwarePaymentSubmission(): () -> Unit = beginPaymentSubmission()

    /**
     * Whether a hardware wallet may sign the send of [session]: not when the invoice of its code was paid or can still
     * be paid over Lightning, which Send tells then. It may when nobody can tell.
     */
    suspend fun maySignHardwareSend(session: Long): Boolean {
        val visit = sendVisit
        if (isSendReplaced(session)) return false
        val invoice = _sendUiState.value.hardwareCodeInvoice ?: return true
        val earlier = invoice.earlierSend(forHardware = true).getOrNull()
        if (earlier != null) refuseHardwareSend(session, visit, earlier)
        return earlier == null && !isSendOver(session, visit)
    }

    private suspend fun refuseHardwareSend(session: Long, visit: Long, earlier: EarlierSend) =
        // Where Send is closed and opened anew, so the next one never gets this
        withContext(Dispatchers.Main.immediate) {
            if (!isSendOver(session, visit)) _sendUiState.update { it.copy(refusedByEarlierSend = earlier) }
        }

    /** The user read that the code was paid or is pending over Lightning: nothing of it stays for the next one. */
    fun onEarlierSendRead() {
        val state = _sendUiState.value
        if (state.refusedByEarlierSend == null) return
        val visit = sendVisit
        _sendUiState.update { it.copy(refusedByEarlierSend = null) }
        setSendEffect(SendEffect.ReturnToCodeEntry)
        viewModelScope.launch {
            // Another payment opened meanwhile empties it itself
            scanMutex.withLock { resetSendState(onlyIf = { !isSendOver(state.session, visit) }) }
        }
    }

    private fun beginPaymentSubmission(): () -> Unit {
        val submission = Any()
        synchronized(activePaymentSubmissions) {
            activePaymentSubmissions.add(submission)
        }
        return {
            synchronized(activePaymentSubmissions) {
                activePaymentSubmissions.remove(submission)
            }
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
        val releasesFeeLock = state.isRetainedHardwarePayment && state.contactPaymentId == null &&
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
        if (!state.isRetainedHardwarePayment || state.contactPaymentId != null) return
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

    /**
     * [isReplaced] says that the payment's Send closed or shows another one by now, so a message tells this one instead
     * of its screen.
     */
    fun onSendSuccess(
        details: NewTransactionSheetDetails,
        allowDuplicateHash: Boolean = false,
        navigate: Boolean = true,
        isReplaced: Boolean = false,
    ) {
        details.paymentHashOrTxId?.let {
            val isNewPayment = synchronized(processedPaymentsLock) {
                processedPayments.add(it)
            }
            if (!isNewPayment && !allowDuplicateHash) {
                Logger.debug("Skipped duplicate processed payment '$it'", context = TAG)
                return
            }
        }

        if (isReplaced) {
            when (details.type) {
                NewTransactionSheetType.LIGHTNING -> notifyPendingPaymentSucceeded(details.paymentHashOrTxId)
                NewTransactionSheetType.ONCHAIN -> notifyOnchainSent(details.paymentHashOrTxId)
            }
            return
        }
        openedSuccess = details.paymentHashOrTxId
        _successSendUiState.update { details }
        linkHardwareContactPayment(details)
        if (navigate) setSendEffect(SendEffect.PaymentSuccess)
    }

    /** Tells how a payment signed on a hardware wallet went if Send shows another one by now, and whether it does. */
    fun tellReplacedHardwareSend(result: HwSendResult): Boolean {
        if (result.session == null || !isSendReplaced(result.session)) return false
        if (result.isPending) {
            notifySendUnresolved()
            return true
        }
        notifyOnchainSent(result.txId)
        hardwareContactPayment?.takeIf { it.first == result.txId }?.let { (txId, publicKey) ->
            setHardwareContact(publicKey, txId, result.walletId)
        }
        return true
    }

    // Paykit's outcome links the payments of this wallet, whose activities it finds by their payment ID.
    private fun linkHardwareContactPayment(details: NewTransactionSheetDetails) {
        val walletId = details.activityWalletId?.takeIf { it != WalletScope.default } ?: return
        val txId = details.paymentHashOrTxId ?: return
        val payment = activeContactPayment ?: return
        setHardwareContact(payment.publicKey, txId, walletId)
    }

    private fun setHardwareContact(publicKey: String, txId: String, walletId: String) {
        viewModelScope.launch {
            activityRepo.setContact(publicKey, txId, syncLdkPayments = false, walletId = walletId)
        }
    }

    private fun handlePaymentPreparationFailure(
        error: Throwable,
        isSendCurrent: Boolean = true,
    ) {
        toast(error)
        if (isSendCurrent) hideSheet()
    }

    fun handleDeeplinkIntent(intent: Intent) {
        if (intent.action !in DEEPLINK_ACTIONS) return
        intent.data?.let { uri ->
            if (PaykitRingReturn.isReturnLink(uri.toString())) {
                viewModelScope.launch { pubkyRepo.onRingReturn(uri.toString())?.let { showRingShopAnswer(it) } }
                return
            }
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
            if (isHighPrioritySheet(_currentSheet.value)) return@launch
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
        if (isHighPrioritySheet(_currentSheet.value)) {
            queuedPairingCodeRequestId = requestId
            return
        }

        // The Connect Hardware flow drives pair-code requests through its own NavHost. An app-wide
        // PairCode sheet has no connect back stack to preserve, so replace its start route when the
        // device requests a new code and force the input state to reset.
        val currentSheet = _currentSheet.value
        if (currentSheet is Sheet.Hardware) {
            if (currentSheet.route is HardwareRoute.PairCode && currentSheet.route.requestId != requestId) {
                beginSheetVisit()
                _currentSheet.update { Sheet.Hardware(route = HardwareRoute.PairCode(requestId)) }
            }
            return
        }

        queuedPairingCodeRequestId = null
        showSheet(Sheet.Hardware(route = HardwareRoute.PairCode(requestId)))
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
        isContactLink: Boolean = PubkyContactLink.matches(uri),
        linkSignIn: PubkySignIn? = if (isContactLink) pubkyRepo.currentSignIn() else null,
    ) = viewModelScope.launch {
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
            linkSignIn = linkSignIn,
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

    private suspend fun handlePubkyAuth(authUrl: String, walletGeneration: Long?) {
        val isSignup = PubkyAuthRequest.isSignupUrl(authUrl)
        val createsIdentity = isSignup &&
            (
                !PubkyAuthRequest.isGrantSignupUrl(authUrl) ||
                    !runSuspendCatching { pubkyRepo.hasIdentity() }.getOrDefault(true)
                )
        if (createsIdentity) {
            if (rejectPubkySignupForExistingIdentity(walletGeneration)) return
            actIfCurrent(walletGeneration) { showPubkyAuthSheet(authUrl, walletGeneration) }
            return
        }

        if (pubkyRepo.publicKey.value == null) {
            if (pubkyRepo.localIdentityPublicKey() == null) return showPubkyIdentityUnavailableToast(walletGeneration)
            actIfCurrent(walletGeneration) { showPubkyAuthSheet(authUrl, walletGeneration) }
            return
        }

        val expectedSigner = pubkyRepo.validExpectedSigner(authUrl)
        val publicKey = pubkyRepo.publicKey.value
        if (expectedSigner != null && publicKey != null &&
            !PubkyAuthRequest.isExpectedSigner(expectedSigner, publicKey)
        ) {
            Logger.warn("Refused auth request for another pubky", context = TAG)
            actIfCurrent(walletGeneration) {
                ToastEventBus.send(
                    type = Toast.ToastType.ERROR,
                    title = context.getString(R.string.profile__auth_error_title),
                    description = PubkyAuthRequestError.SignerMismatch(expectedSigner)
                        .localizedPubkyAuthMessage(context),
                )
            }
            return
        }

        val hasSecretKey = pubkyRepo.hasSecretKey()
        actIfCurrent(walletGeneration) {
            if (hasSecretKey) {
                showPubkyAuthSheet(authUrl, walletGeneration)
                return@actIfCurrent
            }
            ToastEventBus.send(
                type = Toast.ToastType.WARNING,
                title = context.getString(R.string.pubky_auth__use_ring),
                description = context.getString(R.string.pubky_auth__use_ring_desc),
            )
        }
    }

    /**
     * Tells how a shop's request ended in Pubky Ring. Its sheet goes on by itself once Ring approved the shop, or
     * Bitkit itself after a restart, and opens as for any sign-in link when it isn't open: after the unlock, and with
     * the wallet and the pubky ready. The sheet of a link that is used up closes.
     */
    private suspend fun showRingShopAnswer(answer: PaykitRingShopAnswer) {
        val sheet = Sheet.PubkyAuth(answer.link)
        val message = when (answer.ending) {
            PaykitRingShopEnding.APPROVED, PaykitRingShopEnding.UNCONFIRMED, PaykitRingShopEnding.SIGNED_IN -> {
                if (!isShownOrPending(sheet)) {
                    launchScan(
                        source = ScanSource.DEEPLINK,
                        data = answer.link,
                        startDelay = SCREEN_TRANSITION_DELAY,
                        allowPubkyAuth = true,
                    )
                }
                return
            }

            PaykitRingShopEnding.CANCELLED -> return
            PaykitRingShopEnding.FAILED -> R.string.authorized_apps__try_again
            PaykitRingShopEnding.LABEL_TAKEN -> R.string.pubky_auth__service_label_taken
            PaykitRingShopEnding.REFUSED, PaykitRingShopEnding.TIMED_OUT ->
                R.string.profile__auth_approval_service_sign_in_again
        }
        ToastEventBus.send(
            type = Toast.ToastType.ERROR,
            title = context.getString(R.string.profile__auth_error_title),
            description = context.getString(message),
            waitsForUnlock = true,
        )
        if (answer.ending != PaykitRingShopEnding.FAILED && isShownOrPending(sheet)) hideSheet()
    }

    private fun isShownOrPending(sheet: Sheet) = _currentSheet.value == sheet ||
        (sheetTransitionJob?.isActive == true && transitionSheet == sheet)

    private fun showPubkyAuthSheet(authUrl: String, walletGeneration: Long?) {
        if (!isScanCurrent(walletGeneration)) return
        showSheet(Sheet.PubkyAuth(authUrl)) { canPrepareSend(walletGeneration) }
    }

    private suspend fun showPubkyIdentityUnavailableToast(walletGeneration: Long?) {
        val hasIdentity = runSuspendCatching { pubkyRepo.hasIdentity() }.getOrDefault(true)
        actIfCurrent(walletGeneration) {
            if (hasIdentity) {
                ToastEventBus.send(
                    type = Toast.ToastType.ERROR,
                    title = context.getString(R.string.pubky_auth__identity_unavailable),
                    description = context.getString(R.string.pubky_auth__identity_unavailable_desc),
                    visibilityTime = Toast.VISIBILITY_TIME_LONG,
                )
                return@actIfCurrent
            }
            ToastEventBus.send(
                type = Toast.ToastType.WARNING,
                title = context.getString(R.string.pubky_auth__no_identity),
                description = context.getString(R.string.pubky_auth__no_identity_desc),
            )
        }
    }

    private suspend fun rejectPubkySignupForExistingIdentity(walletGeneration: Long?): Boolean {
        val hasIdentity = runSuspendCatching { pubkyRepo.hasIdentity() }.getOrElse {
            actIfCurrent(walletGeneration) {
                ToastEventBus.send(
                    type = Toast.ToastType.ERROR,
                    title = context.getString(R.string.profile__auth_error_title),
                    description = it.localizedPubkyAuthMessage(context),
                )
            }
            return true
        }
        if (!hasIdentity) return false

        actIfCurrent(walletGeneration) {
            ToastEventBus.send(
                type = Toast.ToastType.INFO,
                title = context.getString(R.string.pubky_auth__already_signed_in),
            )
        }
        return true
    }

    // TODO Temporary fix while these schemes can't be decoded https://github.com/synonymdev/bitkit-core/issues/70
    private fun String.removeLightningSchemes(): String = LIGHTNING_SCHEME_PATTERNS.fold(this) { acc, regex ->
        acc.replace(regex, "")
    }

    private fun tryShowTimedSheet(type: TimedSheetType): Boolean {
        if (!canShowTimedSheet()) return false
        beginSheetVisit()
        _currentSheet.update { Sheet.TimedSheet(type) }
        if (type == TimedSheetType.USDT) isUsdtIntroPresented = true
        return true
    }

    fun checkTimedSheets() = timedSheetManager.onHomeScreenEntered(
        canShowSheet = ::canShowTimedSheet,
        showSheet = { tryShowTimedSheet(it) },
    )

    // Contact payments work again.
    private fun hideContactRestart() {
        val shown = listOf(Sheet.ContactRestart, Sheet.TimedSheet(TimedSheetType.CONTACT_RESTART))
        if (_currentSheet.value in shown) hideSheet()
    }

    private suspend fun retryUsdtIntro() {
        if (!isUsdtIntroPresented && usdtSheet.shouldShow()) timedSheetManager.reevaluate()
    }

    private fun canShowTimedSheet() = _isAuthenticated.value && !_showForgotPinSheet.value &&
        _currentSheet.value == null &&
        sheetTransitionJob?.isActive != true &&
        _transactionSheet.value == NewTransactionSheetDetails.EMPTY &&
        !showUsdtEnablePrompt &&
        _payAgainPrompt.value == null &&
        !isScanPendingOrActive() &&
        !_isCriticalUpdateRequired.value

    private fun observePubkySessionConnectivity() {
        viewModelScope.launch {
            isOnline
                .drop(1)
                .filter { it == ConnectivityState.CONNECTED }
                .collect { pubkyRepo.restoreSessionIfNeeded() }
        }
    }

    private var pubkyMaintenanceJob: Job? = null

    /** Keeps the signed-in pubky current while the app is open: its session, identity record and contacts. */
    fun startPubkyMaintenance() {
        if (pubkyMaintenanceJob?.isActive == true) return
        pubkyMaintenanceJob = viewModelScope.launch {
            launch { refreshPubkyContactsWhileOnline() }
            launch { tellEndedPlansOnceUnlocked() }
            isOnline.collectLatest { connectivity ->
                if (connectivity != ConnectivityState.CONNECTED) return@collectLatest
                coroutineScope {
                    launch { if (walletRepo.walletExists()) pubkyRepo.retryDeferredSessionRestoration() }
                    pubkyRepo.republishIdentityIfNeeded()
                    var interval = PUBKY_MAINTENANCE_FIRST_INTERVAL
                    while (true) {
                        delay(interval)
                        interval = PUBKY_MAINTENANCE_INTERVAL
                        if (walletRepo.walletExists()) pubkyRepo.restoreSessionIfNeeded()
                        pubkyRepo.republishIdentityIfNeeded()
                    }
                }
            }
        }
    }

    private suspend fun tellEndedPlansOnceUnlocked() {
        combine(pubkyRepo.legacyEndedPlans, pubkyRepo.publicKey, isAuthenticated) { plans, publicKey, isUnlocked ->
            plans?.takeIf { isUnlocked && PubkyPublicKeyFormat.matches(it.publicKey, publicKey) }
        }.collectLatest { plans ->
            if (plans != null) pubkyRepo.tellLegacyEndedPlans(plans) { showEndedPlans(plans.publicKey) }
        }
    }

    // Stays until closed, and later toasts wait behind it: it is shown once. Returns when it is on screen.
    private suspend fun showEndedPlans(publicKey: String) {
        val toast = Toast(
            type = Toast.ToastType.INFO,
            title = context.getString(R.string.subscriptions__title),
            description = context.getString(R.string.subscriptions__ended_by_update),
            autoHide = false,
            testTag = "SubscriptionsEndedToast",
            interruptible = false,
        )
        showQueued(toast)
        // Left on screen it would tell the next identity.
        viewModelScope.launch {
            combine(pubkyRepo.publicKey, toastManager.currentToast) { signedIn, shown ->
                shown != toast || !PubkyPublicKeyFormat.matches(publicKey, signedIn)
            }.first { it }
            toastManager.dismiss(toast)
        }
    }

    // Returns when [toast] is the one [onScreen]. While others are in front of it the user can sign out or lock the
    // app, so once canceled it leaves the queue again.
    private suspend fun showQueued(toast: Toast, onScreen: StateFlow<Toast?> = toastManager.currentToast) {
        toast(toast)
        try {
            onScreen.first { it == toast }
        } catch (e: CancellationException) {
            toastManager.dismiss(toast)
            throw e
        }
    }

    fun stopPubkyMaintenance() {
        pubkyMaintenanceJob?.cancel()
        pubkyMaintenanceJob = null
    }

    // Until the saved contacts are read once, there is no list to refresh or to add anyone to.
    private suspend fun refreshPubkyContactsWhileOnline() {
        combine(isOnline, pubkyRepo.publicKey, pubkyRepo.contactsLoadVersion) { connectivity, publicKey, version ->
            publicKey.takeIf { connectivity == ConnectivityState.CONNECTED && version > 0L }
        }.distinctUntilChanged().collectLatest { publicKey ->
            if (publicKey == null) return@collectLatest
            coroutineScope {
                launch { pubkyRepo.refreshContacts() }
                launch { while (!pubkyRepo.importLegacyContacts()) delay(LEGACY_CONTACT_IMPORT_RETRY) }
                while (true) {
                    pubkyRepo.importShopContacts()
                    delay(SHOP_CONTACT_IMPORT_INTERVAL)
                }
            }
        }
    }

    fun onAppResumed() {
        viewModelScope.launch {
            if (isOnline.value == ConnectivityState.CONNECTED) pubkyRepo.restoreSessionIfNeeded()
        }
    }

    fun onHomeResumed() {
        checkTimedSheets()
        hwWalletRepo.onAppForegrounded()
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
        private const val MIGRATION_LOADING_TIMEOUT_MS = 120_000L

        /** A new channel can take a moment to become usable. */
        private const val CHANNEL_USABILITY_REFRESH_DELAY_MS = 5_000L
        private const val POST_RESTORE_PRUNE_DELAY_MS = 30_000L
        private const val MIGRATION_AUTH_RESET_DELAY_MS = 500L
        private const val REMOTE_RESTORE_NODE_RESTART_DELAY_MS = 500L
        private const val AUTH_CHECK_INITIAL_DELAY_MS = 1000L
        private const val AUTH_CHECK_SPLASH_DELAY_MS = 500L
        private const val ADDRESS_VALIDATION_DEBOUNCE_MS = 1000L

        /** Longest wait for the saved Pubky session before a sign-in link fails. */
        internal val PUBKY_AUTH_DEEPLINK_TIMEOUT = 60.seconds

        /** Pause between Pubky session restore attempts while a sign-in link waits. */
        private val PUBKY_AUTH_DEEPLINK_RETRY_INTERVAL = 3.seconds

        /** Delays between two checks of the saved Pubky session and identity record while the app is open. */
        private val PUBKY_MAINTENANCE_FIRST_INTERVAL = 30.seconds
        private val PUBKY_MAINTENANCE_INTERVAL = 60.seconds

        /** Delay between two looks for new Shop contacts while the app is open. */
        private val SHOP_CONTACT_IMPORT_INTERVAL = 10.seconds
        private val LEGACY_CONTACT_IMPORT_RETRY = 1.minutes

        /** Test tag of the toast shown while a sign-in link waits for the Pubky session. */
        internal const val PUBKY_AUTH_WAIT_TOAST_TAG = "PubkyAuthWaitToast"
        internal const val NODE_WAIT_TOAST_TAG = "NodeWaitToast"
        private val NODE_WAIT_TOAST_DELAY = 1.seconds

        private const val BITKIT_SCHEME = "bitkit"
        private const val RECOVERY_MODE_DEEPLINK = "recovery-mode"

        private const val USDT_ADDRESS_LENGTH = 42

        /** How long a unified code waits to hear whether its invoice was sent before. */
        private val EARLIER_SEND_TIMEOUT = 3.seconds

        /** How long the review of a request past its deadline waits for the list, which may say that it was paid. */
        private val EXPIRED_REQUEST_READ_TIMEOUT = 2.seconds

        /** How often a request the user opened asks again for its payment details before it gives up. */
        private const val PAYMENT_DETAILS_QUICK_RETRIES = 14
        private val PAYMENT_DETAILS_QUICK_RETRY = 2.seconds

        /** How long the review waits for the limits of an LNURL. */
        private val LNURL_LIMITS_WAIT = 9.seconds

        /** After how long the transfers under way are read again when that failed, longer each time. */
        private val TRANSFERS_RETRY_DELAY = 1.seconds

        /** Why Spending may have to pay another way, or at another fee, than the user reviewed. */
        private val SPENDING_CHANGES = setOf(
            PaykitPaymentFailure.ROUTE_CHANGED,
            PaykitPaymentFailure.FEE_CHANGED,
            PaykitPaymentFailure.BALANCE_TOO_LOW,
            PaykitPaymentFailure.WITHDRAWAL_SETTLING,
        )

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

internal class ContactScan(private val lookup: Job) {
    fun cancel() = lookup.cancel()
}

private data class ScheduledScan(
    val job: Job,
    val normalizedInput: String,
    val mustComplete: Boolean,
    val walletGeneration: Long?,
    val receiptAtStart: Long?,
    var linkSignIn: PubkySignIn?,
)

private class ContactScanSource(val visit: Long, val sheet: Sheet?, val receiptVisit: Long?)

/** The sign-in a contact link's wait loaded the contacts under; the link routes only while it lasts. */
private class AwaitedContacts(val signIn: PubkySignIn?)

private data class DeferredScan(
    val source: ScanSource,
    val data: String,
    val startDelay: Duration,
    val routePubkyKeys: Boolean,
    val allowPubkyAuth: Boolean,
    val suppressQuickPay: Boolean,
    val walletGeneration: Long?,
    val admission: Deferred<Boolean>,
    val receiptAtStart: Long?,
    val linkSignIn: PubkySignIn?,
    /** [PubkyRepo.timesAppWasLeft] as the scan came in: a contact link stops waiting once the app is left later. */
    val timesAppWasLeft: Int,
) {
    val isPubkyAuth: Boolean get() = allowPubkyAuth && PubkyAuthRequest.isProtocolUrl(data)
}

// region send contract
/** Whether the amount and fee on Confirm are final, so a swipe can approve them. */
internal fun SendUiState.canSwipeToPay() = isAmountInputValid &&
    !isFundingSourceLoading &&
    !isContactRouteLoading &&
    isHardwareReviewReady &&
    !(payMethod == SendMethod.ONCHAIN && onchainFeeUi.isLoading)

/**
 * What a swipe on Confirm approves: how much is paid, to whom and how, with its comment and tags. The fee of a
 * Lightning payment is left out, as its estimate comes in while the review can be swiped already.
 */
internal fun SendUiState.swipeTerms(): List<Any?> = listOf(
    amount,
    contactPaymentId,
    address,
    decodedInvoice?.bolt11,
    lnurl,
    selectedFundingSource(),
    spendingOnchain,
    onchainFeeUi.sats.takeIf { payMethod == SendMethod.ONCHAIN },
    comment,
    selectedTags,
)

private fun SendUiState.selectedFundingSource(): SendFundingSource = when {
    paykitUsesUsdt -> SendFundingSource.Usdt
    hardwareWalletId != null -> SendFundingSource.Hardware(hardwareWalletId)
    payMethod == SendMethod.LIGHTNING -> SendFundingSource.Spending
    else -> SendFundingSource.Savings
}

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
    /** Only Spending could pay the request, and it was refused before the node ran, so its review waits for none. */
    val isRefusedWithoutNode: Boolean = false,
    val isMaxAmount: Boolean = false,
    /** The amount was picked with Available on a hardware wallet, so it follows that wallet's exact maximum. */
    val isHardwareMax: Boolean = false,
    val isUnified: Boolean = false,
    val canSwitchWallet: Boolean = false,
    val canSwitchFundingSource: Boolean = false,
    val fundingOptions: ImmutableList<SendFundingOption> = persistentListOf(),
    val isFundingSourceLoading: Boolean = false,
    /** Where a contact is paid from the balance just picked is still being looked up. */
    val isContactRouteLoading: Boolean = false,
    val payMethod: SendMethod = SendMethod.ONCHAIN,
    val selectedTags: ImmutableList<String> = persistentListOf(),
    val decodedInvoice: LightningInvoice? = null,
    val showSanityWarningDialog: SanityWarning? = null,
    val confirmedWarnings: ImmutableList<SanityWarning> = persistentListOf(),
    val shouldConfirmPay: Boolean = false,
    /** The confirmation shows a prepared send's actual mining fee, above the one first reviewed, for approval. */
    val isPreparedFeeReview: Boolean = false,
    val selectedUtxos: ImmutableList<SpendableUtxo>? = null,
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
    /** What the user should know before paying the request. */
    val requestWarnings: ImmutableList<PaymentRequestWarning> = persistentListOf(),
    val hardwareWalletId: String? = null,
    val isRetainedHardwarePayment: Boolean = false,
    val hardwareWalletName: String? = null,
    val hardwareAvailableSats: ULong = 0uL,
    val isInitialSubscriptionPayment: Boolean = false,
    val initialSubscriptionPaymentAutoStartPending: Boolean = false,
    val requiresAmountReview: Boolean = false,
    /** The amount of a scanned on-chain request; the payee set it, so it cannot be edited. */
    val fixedOnchainAmount: ULong? = null,
    /** The invoice of a code read in a hardware wallet's own Send, which pays the code's address. */
    val hardwareCodeInvoice: LightningInvoice? = null,
    /** The code's Lightning payment that keeps the hardware wallet from paying it, told until the user read it. */
    val refusedByEarlierSend: EarlierSend? = null,
    /** What Spending pays, kept while another balance pays the [fixedOnchainAmount] instead. */
    val spendingAmount: ULong? = null,
    /** Whether a first payment waits for a swipe: what it pays isn't all known, or the user picked another balance. */
    val initialSubscriptionPaymentNeedsConfirmation: Boolean = false,
    /** What Paykit pays, as [ContactPaymentContext.id] names it; null for every other send. */
    val contactPaymentId: String? = null,
    val retainedSendCheck: RetainedSendCheck? = null,
    val retainedRetryAmountSats: ULong? = null,
    val paykitRoute: PaykitRouteUi? = null,
) {
    /** What its address is paid: that can ask for another amount than the invoice that is on review. */
    val onchainAmount: ULong
        get() = fixedOnchainAmount ?: amount

    /**
     * Whether it pays all that the hardware wallet can send, which follows the speed. A scanned amount or a payment
     * request's amount is the payee's, so it never does, even when it equals what the wallet can spend.
     */
    val paysHardwareMax: Boolean
        get() = !isPaymentRequest && hardwareWalletId != null && fixedOnchainAmount == null && amount > 0uL &&
            amount == hardwareAvailableSats

    /** Whether it pays a period of a subscription. */
    val isSubscriptionPayment: Boolean
        get() = contactPaymentId?.let { PaykitIncomingRequest.isPeriod(it) } == true

    /** What reaching the payee's on-chain endpoint from Spending costs, while the payment goes that way. */
    val spendingOnchain: PaykitRouteUi.SpendingOnchain?
        get() = paykitRoute?.spendingOnchain?.takeIf { payMethod == SendMethod.LIGHTNING && !paykitUsesUsdt }

    private val currentRetainedSendCheck: RetainedSendCheck?
        get() = retainedSendCheck?.takeIf {
            it.walletId == hardwareWalletId && it.address == address && it.amountSats == amount
        }

    /** An ordinary hardware send cannot be confirmed before its durable record has been read. */
    val isRetainedSendCheckPending: Boolean
        get() = hardwareWalletId != null && contactPaymentId == null && currentRetainedSendCheck == null

    val needsRetainedSendWarning: Boolean
        get() = currentRetainedSendCheck?.isBlocking == true &&
            SanityWarning.RETAINED_HARDWARE_SEND !in confirmedWarnings

    /** The wallet whose retained send the user accepted replacing for the payment on review. */
    val retainedSendToReplace: String?
        get() = currentRetainedSendCheck
            ?.takeIf { it.isBlocking && SanityWarning.RETAINED_HARDWARE_SEND in confirmedWarnings }
            ?.walletId

    val paysLnurl: Boolean
        get() = lnurl is LnurlParams.LnurlPay && payMethod == SendMethod.LIGHTNING

    /** [comment], cut to the length its LNURL takes. */
    fun limitComment(comment: String): String =
        (lnurl as? LnurlParams.LnurlPay)?.data?.limitComment(comment).orEmpty()

    val awaitsSparkMaxFee: Boolean
        get() = isAmountlessLightningInvoice && pendingSparkMaxInvoice != null &&
            pendingSparkMaxInvoice == decodedInvoice?.bolt11

    val isAmountlessLightningInvoice: Boolean
        get() = payMethod == SendMethod.LIGHTNING && decodedInvoice?.amountSatoshis == 0uL &&
            lnurl == null && paykitRoute == null && !isPaymentRequest && !paykitUsesUsdt

    val canSwitchBitcoinFundingSource: Boolean
        get() = fundingOptions.count { it.enabled && it.source != SendFundingSource.Usdt } > 1

    /** A payment request's confirm step also switches between bitcoin and USDT. */
    val canSwitchConfirmFundingSource: Boolean
        get() = when {
            isPaymentRequest && usdtRecipient != null -> fundingOptions.count { it.enabled } > 1
            paykitUsesUsdt -> false
            else -> canSwitchBitcoinFundingSource
        }

    val fixedLightningAmount: ULong?
        get() = (if (lnurl == null) decodedInvoice?.amountSatoshis else fixedLnurlAmount)?.takeIf {
            it > 0u && !paykitUsesUsdt && payMethod == SendMethod.LIGHTNING
        }

    /** The one amount an LNURL has; none beside a contact's other ways to pay, where the amount is entered. */
    private val fixedLnurlAmount: ULong?
        get() = when (lnurl) {
            is LnurlParams.LnurlPay -> lnurl.data.takeIf { paykitRoute == null && it.isFixedAmount() }?.minSendableSat()
            is LnurlParams.LnurlWithdraw -> lnurl.data.takeIf { it.hasOneAmount() }?.minWithdrawableSat()
            null -> null
        }

    val isHardwareFeeReady: Boolean
        get() = hardwareWalletId == null || (!onchainFeeUi.isLoading && !onchainFeeUi.requiresRefresh)

    val isHardwareReviewReady: Boolean
        get() = isHardwareFeeReady && !isRetainedSendCheckPending

    val isAmountEditable: Boolean
        get() = !isPaymentRequest && fixedLightningAmount == null &&
            !(payMethod == SendMethod.ONCHAIN && fixedOnchainAmount != null)

    val shouldAutomaticallyPay: Boolean
        get() = isInitialSubscriptionPayment && hardwareWalletId == null && spendingOnchain == null &&
            !initialSubscriptionPaymentNeedsConfirmation && !requiresAmountReview
}

@Immutable
data class OnchainFeeUi(
    val rate: FeeRate = FeeRate.fromSpeed(TransactionSpeed.default()),
    val sats: Long? = null,
    /** The coins [sats] is for, null when it is for whichever the wallet picks. */
    val coins: ImmutableList<OutPoint>? = null,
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

/**
 * Whether this Savings send waits for the wallet's first on-chain sync ever: before it the wallet has no coins, so the
 * fee estimate falls back to a placeholder. A wallet synced on an earlier run estimates from its stored coins. A
 * hardware wallet pays from its own coins, a prepared fee review was estimated already, and a USDT payment leaves
 * Savings out.
 */
internal fun SendUiState.awaitsSavingsSync(hasSavingsHistory: Boolean): Boolean =
    payMethod == SendMethod.ONCHAIN && hardwareWalletId == null && !isPreparedFeeReview && !paykitUsesUsdt &&
        !hasSavingsHistory

/** Whether Savings makes this payment to a contact that has no Lightning endpoint, so it waits for no channel. */
internal val SendUiState.needsNoChannel: Boolean
    get() = payMethod == SendMethod.ONCHAIN && paykitRoute != null && paykitRoute.lightningSats == null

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
    if (contactPaymentId != null || hardwareWalletId != walletId ||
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

sealed class SendEffect {
    data class PopBack(val route: SendRoute) : SendEffect()
    data object NavigateToAddress : SendEffect()
    data object NavigateToAmount : SendEffect()
    data object ReturnToAmount : SendEffect()
    data object NavigateToScan : SendEffect()
    data object NavigateToConfirm : SendEffect()

    /** Signs the send of [session], see [SendUiState.session]. */
    data class NavigateToHardwareSign(val session: Long) : SendEffect()
    data object NavigateToWithdrawConfirm : SendEffect()
    data object NavigateToWithdrawError : SendEffect()
    data object NavigateToCoinSelection : SendEffect()
    data object NavigateToQuickPay : SendEffect()
    data object NavigateToFee : SendEffect()
    data object NavigateToFeeCustom : SendEffect()
    data object NavigateToComingSoon : SendEffect()
    data object NavigateToContacts : SendEffect()
    data object PaymentSuccess : SendEffect()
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
    data object NavigateToUsdtReview : SendEffect()

    /** Shows [route] in place of the other asset's review of the send of [session]. */
    data class ShowPaykitConfirmation(val route: SendRoute, val session: Long) : SendEffect()

    /** Shows the review again, ready for another swipe, as the last one paid nothing. */
    data object ReviewAgain : SendEffect()

    /** Shows the screen the last code was entered on, for another one. */
    data object ReturnToCodeEntry : SendEffect()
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

    data class CoinSelectionContinue(val utxos: List<SpendableUtxo>) : SendEvent

    /** A comment typed on the review of the send of [session], see [SendUiState.session]. */
    data class CommentChange(val value: String, val session: Long) : SendEvent

    /** A swipe on the review of the send of [session], see [SendUiState.session]. */
    data class SwipeToPay(val session: Long) : SendEvent
    data object StartInitialSubscriptionPayment : SendEvent
    data object CancelInitialSubscriptionPayment : SendEvent
    data object SpeedAndFee : SendEvent
    data object PaymentMethodSwitch : SendEvent
    data class PaymentMethodSelect(val source: SendFundingSource) : SendEvent

    /** What the balance [source] needs was loaded by [wait], so the payment switches to it. */
    data class FundingSourceReady(val source: SendFundingSource, val wait: Job) : SendEvent
    data class ConfirmAmountWarning(val warning: SanityWarning) : SendEvent
    data class EstimateMaxRoutingFee(val bolt11: String, val maxSendSats: ULong) : SendEvent
    data object DismissAmountWarning : SendEvent
    data object PayConfirmed : SendEvent
    data object ClearPayConfirmation : SendEvent
    data object CancelPayConfirmation : SendEvent
    data object BackToAmount : SendEvent
    data object NavToAddress : SendEvent
    data object Contacts : SendEvent
}

/** [event] with the send session, the visit of Send and the screen it was sent in. */
private data class QueuedSendEvent(val event: SendEvent, val session: Long, val visit: Long, val screen: Long)

/** The [job] that loads what a switch to [source] needs, for the send of [session]. */
private class FundingSourceWait(val source: SendFundingSource, val session: Long, val job: Job)

private fun SendEvent.changesReviewedSend(): Boolean = when (this) {
    SendEvent.SpeedAndFee, SendEvent.BackToAmount, SendEvent.NavToAddress, SendEvent.PaymentMethodSwitch,
    is SendEvent.PaymentMethodSelect, is SendEvent.CommentChange -> true

    else -> false
}

/** A payment going out; one that [endsWithSend] no longer holds back the next once its send is dismissed. */
private class PaymentSubmission(val endsWithSend: Boolean)

/** What the payer approved by a swipe. The payment may cost [onchainFee] at most, or less. */
private data class SwipedSend(
    val session: Long,
    val amount: ULong,
    val source: SendFundingSource,
    val onchainFee: OnchainFeeUi,
    val comment: String,
    val tags: List<String>,
    /** [SendUiState.initialSubscriptionPaymentNeedsConfirmation] at the swipe. */
    val needsConfirmation: Boolean,
)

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

private class PaykitRequestRetryUnavailableError : AppError("Paykit request payments are unavailable")

/** One attempt of Send to pay a Lightning invoice. */
private class LightningAttempt {
    /** Whether Send still waits for how it ends. */
    @Volatile
    var isAwaited = true

    /** What said meanwhile that the payment failed, which is left to Send. It can be an earlier attempt's. */
    val failureUpdate = MutableStateFlow<NodeEventUpdate?>(null)
    val failure: Event.PaymentFailed? get() = failureUpdate.value?.event as? Event.PaymentFailed
}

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

    @Stable
    data class Bolt11(override val sats: ULong, val bolt11: String) : QuickPayData

    @Stable
    data class LnurlPay(override val sats: ULong, val data: LnurlPayData) : QuickPayData
}

@Stable
data class QuickPayRequest(
    val data: QuickPayData,
    /** The wallet's lock count when the scan behind this request started. */
    val lockGeneration: Long,
    /**
     * A rescan of a payment QuickPay already tracks: it shows that payment's status without waiting for the node, and
     * never sends a new payment should the tracked one end first.
     */
    val replaysOpenPayment: Boolean = false,
    val id: String = UUID.randomUUID().toString(),
)
// endregion

internal sealed interface PubkyKeyRoute {
    data object Dropped : PubkyKeyRoute
    data object None : PubkyKeyRoute
    data class Open(val route: Routes) : PubkyKeyRoute
}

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
