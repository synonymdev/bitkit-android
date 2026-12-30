package to.bitkit.viewmodels

import android.Manifest
import android.app.Activity
import android.app.Application
import android.app.NotificationManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.nfc.NfcAdapter
import androidx.core.net.toUri
import androidx.lifecycle.viewModelScope
import androidx.navigation.NavDestination.Companion.hasRoute
import androidx.navigation.NavHostController
import androidx.navigation.compose.ComposeNavigator
import androidx.navigation.compose.composable
import androidx.navigation.createGraph
import androidx.test.core.app.ApplicationProvider
import app.cash.turbine.test
import com.synonym.bitkitcore.AddressType
import com.synonym.bitkitcore.FeeRates
import com.synonym.bitkitcore.IBtInfo
import com.synonym.bitkitcore.IBtInfoOnchain
import com.synonym.bitkitcore.LightningActivity
import com.synonym.bitkitcore.LightningInvoice
import com.synonym.bitkitcore.LnurlAuthData
import com.synonym.bitkitcore.LnurlPayData
import com.synonym.bitkitcore.LnurlWithdrawData
import com.synonym.bitkitcore.NetworkType
import com.synonym.bitkitcore.OnChainInvoice
import com.synonym.bitkitcore.PaymentState
import com.synonym.bitkitcore.PaymentType
import com.synonym.bitkitcore.Scanner
import com.synonym.bitkitcore.UsdtDestination
import com.synonym.bitkitcore.UsdtException
import com.synonym.bitkitcore.UsdtPaymentRequest
import com.synonym.bitkitcore.UsdtQuote
import com.synonym.bitkitcore.UsdtTransfer
import com.synonym.bitkitcore.UsdtTransferStatus
import com.synonym.bitkitcore.ValidationResult
import com.synonym.paykit.AccountLoss
import com.synonym.paykit.AccountLossReason
import com.synonym.paykit.AllowanceStatus
import com.synonym.paykit.Amount
import com.synonym.paykit.AppApprovalOutcome
import com.synonym.paykit.BillingPeriod
import com.synonym.paykit.ConversionRate
import com.synonym.paykit.PaymentOutcome
import com.synonym.paykit.PaymentRefusal
import com.synonym.paykit.RefusalKind
import com.synonym.paykit.RequestConversion
import com.synonym.paykit.RequestId
import com.synonym.paykit.WalletException
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.persistentMapOf
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonPrimitive
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.lightningdevkit.ldknode.ChannelDetails
import org.lightningdevkit.ldknode.Event
import org.lightningdevkit.ldknode.OutPoint
import org.lightningdevkit.ldknode.PaymentFailureReason
import org.lightningdevkit.ldknode.SpendableUtxo
import org.lightningdevkit.ldknode.SyncType
import org.lightningdevkit.ldknode.TransactionDetails
import org.lightningdevkit.ldknode.TxOutput
import org.mockito.Mockito
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.argThat
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.atLeast
import org.mockito.kotlin.atLeastOnce
import org.mockito.kotlin.check
import org.mockito.kotlin.clearInvocations
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.eq
import org.mockito.kotlin.inOrder
import org.mockito.kotlin.isNull
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyBlocking
import org.mockito.kotlin.whenever
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import to.bitkit.App
import to.bitkit.BuildConfig
import to.bitkit.CurrentActivity
import to.bitkit.R
import to.bitkit.data.AppCacheData
import to.bitkit.data.CacheStore
import to.bitkit.data.SettingsData
import to.bitkit.data.SettingsStore
import to.bitkit.data.SparkSendAttempt
import to.bitkit.data.UsdtPreference
import to.bitkit.data.WalletConnectionRecovery
import to.bitkit.data.dto.PlatformDetails
import to.bitkit.data.dto.Platforms
import to.bitkit.data.dto.ReleaseInfoDTO
import to.bitkit.data.entities.TransferEntity
import to.bitkit.data.keychain.Keychain
import to.bitkit.data.keychain.RECOVERY_PIN_EXHAUSTED
import to.bitkit.data.keychain.hasPendingWalletRestore
import to.bitkit.domain.commands.NotifyPaymentReceived
import to.bitkit.domain.commands.NotifyPaymentReceivedHandler
import to.bitkit.env.Defaults
import to.bitkit.env.Env
import to.bitkit.ext.createChannelDetails
import to.bitkit.ext.fromHex
import to.bitkit.ext.runSuspendCatching
import to.bitkit.ext.toHex
import to.bitkit.ext.totalNextOutboundHtlcLimitSats
import to.bitkit.models.BalanceState
import to.bitkit.models.ConvertedAmount
import to.bitkit.models.FeeRate
import to.bitkit.models.FxRate
import to.bitkit.models.HwFundingSignedTx
import to.bitkit.models.HwWallet
import to.bitkit.models.HwWalletReceivedTx
import to.bitkit.models.NewTransactionSheetDetails
import to.bitkit.models.NewTransactionSheetDirection
import to.bitkit.models.NewTransactionSheetType
import to.bitkit.models.NodeLifecycleState
import to.bitkit.models.PaykitAmount
import to.bitkit.models.PaykitAsset
import to.bitkit.models.PubkyProfile
import to.bitkit.models.PubkyPublicKeyFormat
import to.bitkit.models.SamRockPaymentMethod
import to.bitkit.models.SamRockSetupRequest
import to.bitkit.models.Toast
import to.bitkit.models.TransactionSpeed
import to.bitkit.models.TransferType
import to.bitkit.models.TransportType
import to.bitkit.models.USD
import to.bitkit.models.WalletScope
import to.bitkit.repositories.ActivityRepo
import to.bitkit.repositories.BackupRepo
import to.bitkit.repositories.BlocktankRepo
import to.bitkit.repositories.BlocktankState
import to.bitkit.repositories.ConnectivityRepo
import to.bitkit.repositories.ConnectivityState
import to.bitkit.repositories.CurrencyRepo
import to.bitkit.repositories.CurrencyState
import to.bitkit.repositories.HealthRepo
import to.bitkit.repositories.HwRetainedSend
import to.bitkit.repositories.HwRetainedSendRepo
import to.bitkit.repositories.HwWalletRepo
import to.bitkit.repositories.LightningRail
import to.bitkit.repositories.LightningRepo
import to.bitkit.repositories.LightningState
import to.bitkit.repositories.LnurlPayInvoiceMismatchError
import to.bitkit.repositories.NodeEventUpdate
import to.bitkit.repositories.NodeNotRunningError
import to.bitkit.repositories.OnchainPreparedReceipt
import to.bitkit.repositories.OnchainSendAttempt
import to.bitkit.repositories.OnchainSendBlockedError
import to.bitkit.repositories.OnchainSendEvidence
import to.bitkit.repositories.OnchainSendInput
import to.bitkit.repositories.OnchainSendNotDispatchedError
import to.bitkit.repositories.OnchainSendOutcome
import to.bitkit.repositories.OnchainSendPendingError
import to.bitkit.repositories.PaykitAppsRepo
import to.bitkit.repositories.PaykitLegacyImport
import to.bitkit.repositories.PaymentAbortedBeforeSend
import to.bitkit.repositories.PaymentPendingException
import to.bitkit.repositories.PendingPaymentRepo
import to.bitkit.repositories.PendingPaymentResolution
import to.bitkit.repositories.PreActivityMetadataRepo
import to.bitkit.repositories.PubkyIdentityReadiness
import to.bitkit.repositories.PubkyRepo
import to.bitkit.repositories.PubkySignIn
import to.bitkit.repositories.QuickPayCompletionKind
import to.bitkit.repositories.QuickPayCompletionOutcome
import to.bitkit.repositories.QuickPayPaymentFailedError
import to.bitkit.repositories.QuickPayRepo
import to.bitkit.repositories.SamRockRepo
import to.bitkit.repositories.SettledReceiveAddress
import to.bitkit.repositories.SettledReceiveInvoice
import to.bitkit.repositories.SparkExitRepo
import to.bitkit.repositories.SparkExitState
import to.bitkit.repositories.SparkWithdrawalSettlement
import to.bitkit.repositories.TransferRepo
import to.bitkit.repositories.UsdtPreferencesRepo
import to.bitkit.repositories.UsdtRepo
import to.bitkit.repositories.UsdtWalletState
import to.bitkit.repositories.WakeRepo
import to.bitkit.repositories.WalletRepo
import to.bitkit.repositories.WalletState
import to.bitkit.repositories.WidgetsRepo
import to.bitkit.repositories.parseUsdtPaymentRequest
import to.bitkit.security.PinResult
import to.bitkit.security.PinVerifier
import to.bitkit.security.WipeCoordinator
import to.bitkit.security.WipeState
import to.bitkit.services.ActivityService
import to.bitkit.services.AppUpdaterService
import to.bitkit.services.CoreService
import to.bitkit.services.LnurlWithdrawResponse
import to.bitkit.services.MigrationService
import to.bitkit.services.NodeServiceFgState
import to.bitkit.services.PendingChannelMigration
import to.bitkit.services.PubkyService
import to.bitkit.services.paykit.PaykitAccountLoss
import to.bitkit.services.paykit.PaykitAllowance
import to.bitkit.services.paykit.PaykitAllowanceEvent
import to.bitkit.services.paykit.PaykitAppOutcomeEffects
import to.bitkit.services.paykit.PaykitAutomaticPayments
import to.bitkit.services.paykit.PaykitBitcoin
import to.bitkit.services.paykit.PaykitDestination
import to.bitkit.services.paykit.PaykitFirstPayment
import to.bitkit.services.paykit.PaykitIncomingRequest
import to.bitkit.services.paykit.PaykitLivePaymentRails
import to.bitkit.services.paykit.PaykitMethodAttempt
import to.bitkit.services.paykit.PaykitOffer
import to.bitkit.services.paykit.PaykitPayResult
import to.bitkit.services.paykit.PaykitPayment
import to.bitkit.services.paykit.PaykitPaymentFailure
import to.bitkit.services.paykit.PaykitPaymentPlan
import to.bitkit.services.paykit.PaykitPaymentScreen
import to.bitkit.services.paykit.PaykitRailNotSent
import to.bitkit.services.paykit.PaykitRailOnchainSend
import to.bitkit.services.paykit.PaykitRequestNotifications
import to.bitkit.services.paykit.PaykitRequestsError
import to.bitkit.services.paykit.PaykitRingShopAnswer
import to.bitkit.services.paykit.PaykitRingShopEnding
import to.bitkit.services.paykit.PaykitSavingsRetry
import to.bitkit.services.paykit.PaykitSignedTransaction
import to.bitkit.services.paykit.PaykitSpendingQuote
import to.bitkit.services.paykit.PaykitUsdtProfile
import to.bitkit.services.paykit.PaykitWalletAllowances
import to.bitkit.services.paykit.PaykitWalletClosedError
import to.bitkit.services.paykit.PaykitWalletRequests
import to.bitkit.services.paykit.PaykitWalletService
import to.bitkit.services.paykit.SubscriptionFrequency
import to.bitkit.services.paykit.doubtSinceLoss
import to.bitkit.services.paykit.pausedWalletError
import to.bitkit.test.BaseUnitTest
import to.bitkit.ui.Routes
import to.bitkit.ui.components.AllowanceRoute
import to.bitkit.ui.components.Sheet
import to.bitkit.ui.components.SubscriptionRoute
import to.bitkit.ui.components.TimedSheetType
import to.bitkit.ui.pushNotification
import to.bitkit.ui.screens.paymentrequests.PaymentRequestPresenter
import to.bitkit.ui.screens.paymentrequests.PaymentRequestWarning
import to.bitkit.ui.screens.wallets.send.HwRequestPayment
import to.bitkit.ui.screens.wallets.send.HwRetainedSendStatus
import to.bitkit.ui.screens.wallets.send.HwSendResult
import to.bitkit.ui.shared.toast.ToastEventBus
import to.bitkit.ui.shared.toast.ToastQueueManager
import to.bitkit.ui.sheets.SendRoute
import to.bitkit.ui.sheets.hardware.HardwareRoute
import to.bitkit.ui.sheets.navigateOverSendApproval
import to.bitkit.ui.theme.TRANSITION_SCREEN_MS
import to.bitkit.ui.utils.NumberPadInputHandler
import to.bitkit.ui.utils.ScreenDeepLinks
import to.bitkit.ui.utils.sendPaused
import to.bitkit.ui.utils.showToast
import to.bitkit.usecases.FormatMoneyValue
import to.bitkit.utils.AppError
import to.bitkit.utils.ServiceError
import to.bitkit.utils.SignedTransactionId
import to.bitkit.utils.timedsheets.TimedSheetManager
import to.bitkit.utils.timedsheets.sheets.BackupTimedSheet
import to.bitkit.utils.timedsheets.sheets.ContactRestartTimedSheet
import to.bitkit.utils.timedsheets.sheets.UsdtTimedSheet
import to.bitkit.utils.timedsheets.sheets.WatchPairTimedSheet
import java.math.BigDecimal
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.ExperimentalTime
import kotlin.time.Instant
import com.synonym.bitkitcore.Activity as BitkitActivity

@OptIn(ExperimentalCoroutinesApi::class, ExperimentalTime::class)
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34])
class AppViewModelSendFlowTest : BaseUnitTest() {

    private lateinit var sut: AppViewModel

    private val context = mock<Context>()
    private val lightningRepo = mock<LightningRepo>()

    /** Whether Spark is ready in a wallet without channels, so it can pay a request before the node runs. */
    private val isSparkAloneReady = MutableStateFlow(false)
    private val walletRepo = mock<WalletRepo>()
    private val hwWalletRepo = mock<HwWalletRepo>()
    private val hwRetainedSendRepo = mock<HwRetainedSendRepo>()
    private val settingsStore = mock<SettingsStore>()
    private val currencyRepo = mock<CurrencyRepo>()
    private val connectivityRepo = mock<ConnectivityRepo>()
    private val healthRepo = mock<HealthRepo>()
    private val pendingPaymentRepo = mock<PendingPaymentRepo>()
    private val backupRepo = mock<BackupRepo>()
    private val activityRepo = mock<ActivityRepo>()
    private val preActivityMetadataRepo = mock<PreActivityMetadataRepo>()
    private val blocktankRepo = mock<BlocktankRepo>()
    private val appUpdaterService = mock<AppUpdaterService>()
    private val notifyPaymentReceivedHandler = mock<NotifyPaymentReceivedHandler>()
    private val cacheStore = mock<CacheStore>()
    private val quickPayRepo = mock<QuickPayRepo>()
    private val quickPayUnhandledFailures = MutableSharedFlow<Throwable>(extraBufferCapacity = 8)
    private val transferRepo = mock<TransferRepo>()
    private val sparkExitRepo = mock<SparkExitRepo>()
    private val signInEnds = MutableSharedFlow<Unit>()
    private val paykitAppsRepo = mock<PaykitAppsRepo> {
        on { untoldOutcomes } doReturn emptyFlow()
        on { signInEnds } doReturn signInEnds
    }
    private val migrationService = mock<MigrationService>()
    private val coreService = mock<CoreService>()
    private val nodeServiceFgState = NodeServiceFgState()
    private val activityService = mock<ActivityService>()
    private val keychain = mock<Keychain>()
    private val pubkyRepo = mock<PubkyRepo>()
    private val savingsSync = MutableStateFlow(LightningState(nodeLifecycleState = NodeLifecycleState.Running))
    private val usdtRepo = mock<UsdtRepo>()
    private val usdtState = MutableStateFlow(UsdtWalletState(balance = 1_000_000u))
    private val samRockRepo = mock<SamRockRepo>()
    private val widgetsRepo = mock<WidgetsRepo>()
    private val wakeRepo = mock<WakeRepo>()
    private val formatMoneyValue = mock<FormatMoneyValue>()
    private val clipboardManager = mock<ClipboardManager>()
    private val toastManager = mock<ToastQueueManager>()
    private val legacyEndedPlans = MutableStateFlow<PaykitLegacyImport.EndedPlans?>(null)
    private val toastState = MutableStateFlow<Toast?>(null)
    private val pinVerifier = mock<PinVerifier>()
    private val wipeCoordinator = mock<WipeCoordinator>()
    private val wipeState = MutableStateFlow<WipeState>(WipeState.Idle)

    private val balanceState = MutableStateFlow(BalanceState())
    private val lightningState = MutableStateFlow(LightningState())
    private val connectivityState = MutableStateFlow(ConnectivityState.CONNECTED)
    private val pubkyContactsLoadVersion = MutableStateFlow(0L)
    private val hwReceivedTxs = MutableSharedFlow<HwWalletReceivedTx>()
    private val hwWallets = MutableStateFlow(persistentListOf<HwWallet>())
    private val needsPairingCode = MutableStateFlow(false)
    private val pairingCodeRequestId = MutableStateFlow<Long?>(null)
    private val settingsData = MutableStateFlow(SettingsData())
    private val isRecoveryMode = MutableStateFlow(false)
    private val isSparkReady = MutableStateFlow(false)
    private val isPaykitEnabled = MutableStateFlow(false)
    private val isPaykitSwitchOn = MutableStateFlow(true)
    private val walletState = MutableStateFlow(WalletState())
    private val nodeEventUpdates = MutableSharedFlow<NodeEventUpdate>()
    private val pubkyPublicKey = MutableStateFlow<String?>(null)
    private val pubkySignIn = MutableStateFlow<PubkySignIn?>(null)
    private val pubkyBackupStateVersion = MutableStateFlow(0L)
    private val adoptedSourceLost = MutableStateFlow(false)
    private val contactImportFailure = MutableStateFlow<Throwable?>(null)
    private val requestChanges = MutableSharedFlow<Unit>()
    private val expiredRequests = MutableSharedFlow<List<PaykitIncomingRequest>>()
    private val paymentRequestPresenter = mock<PaymentRequestPresenter> {
        on { changes } doReturn requestChanges
        on { payableCount } doReturn MutableStateFlow(0)
        on { expired } doReturn expiredRequests
    }
    private val paykitWalletService = mock<PaykitWalletService>()
    private var readClock: () -> Instant = Clock.System::now
    private val paykitRequests = mock<PaykitWalletRequests> {
        on { isUsdtEnabled } doReturn { false }
        on { receivedLists } doReturn MutableStateFlow(emptyMap())
        on { isContact(any()) } doReturn false
        on { hasSentList(any()) } doReturn false
        on { isAutomatic(any(), any()) } doReturn false
        on { isAttempted(any(), any()) } doReturn false
        on { changes } doReturn requestChanges
        on { isFeedReadable() } doReturn true
        on { refusalCode(any()) } doAnswer { (it.arguments.first() as? Refusal)?.code }
        on { refusal(any()) } doAnswer { (it.arguments.first() as? Refusal)?.result }
    }
    private val paykitRails = mock<PaykitLivePaymentRails>()
    private val paykitSavingsRetry = mock<PaykitSavingsRetry>()
    private val allowanceOffers = MutableStateFlow<List<PaykitAllowance>>(emptyList())
    private val walletAllowances = mock<PaykitWalletAllowances> { on { offersToAnnounce } doReturn allowanceOffers }
    private val allowanceEvents = MutableSharedFlow<PaykitAllowanceEvent>()
    private val namedContacts = MutableStateFlow<List<PubkyProfile>>(emptyList())
    private val automaticPayments = mock<PaykitAutomaticPayments> { on { events } doReturn allowanceEvents }
    private val isRestoringPubkySession = MutableStateFlow(false)
    private val sparkWithdrawalSettlements = MutableSharedFlow<SparkWithdrawalSettlement>(extraBufferCapacity = 8)
    private val testPublicKey = "pubky3rsduhcxpw74snwyct86m38c63j3pq8x4ycqikxg64roik8yw5xy"
    private val signupAuthUrl =
        "pubkyring://signup?hs=homeserver&relay=https://relay&secret=request&caps=/pub/example/:rw"
    private val legacyAuthorizedSignupAuthUrl = signupAuthUrl.replace("pubkyring://", "pubkyauth://")
    private val directSignupAuthUrl = "pubkyauth://direct_signup?hs=homeserver&st=invite"
    private val legacyDirectSignupAuthUrl = "pubkyauth://signup?hs=homeserver&st=invite"

    private val usdtEnabled = MutableStateFlow(true)
    private val usdtPreferences: UsdtPreferencesRepo = mock {
        on { enabled }.thenReturn(usdtEnabled)
        on { visible }.thenReturn(flowOf(true))
    }
    private val timedSheetManager = mock<TimedSheetManager>()
    private val accountLoss = MutableStateFlow<PaykitAccountLoss.State>(PaykitAccountLoss.State.None)
    private val contactRestartSheet = mock<ContactRestartTimedSheet> {
        on { type } doReturn TimedSheetType.CONTACT_RESTART
        on { priority } doReturn TimedSheetType.CONTACT_RESTART.priority
        on { loss } doReturn accountLoss
        onBlocking { shouldShow() } doReturn false
    }
    private val watchChanges = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    private val watchPairSheet = mock<WatchPairTimedSheet> {
        on { type } doReturn TimedSheetType.WATCH_PAIR
        on { priority } doReturn TimedSheetType.WATCH_PAIR.priority
        on { watchChanges() } doReturn watchChanges
        onBlocking { shouldShow() } doReturn false
    }
    private fun presentTimedSheet(type: TimedSheetType): Boolean {
        val method = AppViewModel::class.java.getDeclaredMethod("tryShowTimedSheet", TimedSheetType::class.java)
        method.isAccessible = true
        return method.invoke(sut, type) as Boolean
    }
    private val timedSheetType = MutableStateFlow<TimedSheetType?>(null)

    @Before
    fun setUp() {
        whenever { lightningRepo.isOwnSparkInvoice(any(), any()) }.thenReturn(false)
        timedSheetType.value = null
        hwWallets.value = persistentListOf()
        stubRepositories()
        sut = createViewModel()
    }

    @After
    fun tearDown() {
        App.currentActivity = null
    }

    @Test
    fun `recovery PIN policy waits for durable settings before exposing disabled`() = test {
        val loaded = CompletableDeferred<to.bitkit.data.SettingsData>()
        whenever(settingsStore.data).thenReturn(kotlinx.coroutines.flow.flow { emit(loaded.await()) })
        sut.recoveryPinRequired.test {
            assertEquals(null, awaitItem())
            runCurrent()
            expectNoEvents()
            loaded.complete(to.bitkit.data.SettingsData(isPinEnabled = true))
            assertEquals(true, awaitItem())
            awaitComplete()
        }
    }

    @Test
    fun `recovery requires an existing keychain PIN even when settings say disabled`() = test {
        whenever(keychain.loadString(Keychain.Key.PIN.name)).thenReturn("test-pin")
        sut.recoveryPinRequired.test {
            assertEquals(null, awaitItem())
            assertEquals(true, awaitItem())
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `unreadable recovery PIN never becomes disabled`() = test {
        whenever(keychain.loadString(Keychain.Key.PIN.name)).thenThrow(IllegalStateException("unreadable test PIN"))
        sut.recoveryPinRequired.test {
            assertEquals(null, awaitItem())
            assertEquals(null, awaitItem())
            awaitComplete()
        }
    }

    @Test
    fun `recovery PIN exhaustion stays bounded without automatic wipe`() = test {
        whenever(context.getString(R.string.common__error)).thenReturn("Error")
        whenever(context.getString(R.string.security__recovery_pin_exhausted)).thenReturn("No PIN attempts left")
        clearInvocations(toastManager)
        val access = mock<Keychain.BlockingAccess>()
        whenever(keychain.accessBlocking<Boolean>(any())).thenAnswer {
            it.getArgument<Keychain.BlockingAccess.() -> Boolean>(0).invoke(access)
        }
        whenever(access.load(Keychain.Key.PIN.name)).thenReturn("test-pin".toByteArray())
        var attempts = "1"
        whenever(access.load(Keychain.Key.PIN_ATTEMPTS_REMAINING.name)).thenAnswer { attempts.toByteArray() }
        org.mockito.kotlin.doAnswer {
            attempts = it.getArgument<ByteArray>(1).decodeToString()
            Unit
        }.whenever(access).upsert(eq(Keychain.Key.PIN_ATTEMPTS_REMAINING.name), any())
        sut.mainScreenEffect.test {
            assertFalse(sut.validateRecoveryPin("wrong"))
            assertEquals(RECOVERY_PIN_EXHAUSTED, attempts)
            verify(toastManager).enqueue(check { assertEquals("No PIN attempts left", it.description) })
            assertFalse(sut.validateRecoveryPin("test-pin"))
            assertFalse(sut.validateRecoveryPin("wrong"))
            verify(toastManager, times(3)).enqueue(check { assertEquals("No PIN attempts left", it.description) })
            runCurrent()
            expectNoEvents()
            verify(access, times(1)).upsert(eq(Keychain.Key.PIN_ATTEMPTS_REMAINING.name), any())
            verify(access, never()).delete(any())
        }
    }

    @Test
    fun `correct final recovery PIN survives a failed counter reset`() = test {
        val access = mock<Keychain.BlockingAccess>()
        whenever(keychain.accessBlocking<Boolean>(any())).thenAnswer {
            it.getArgument<Keychain.BlockingAccess.() -> Boolean>(0).invoke(access)
        }
        val counter = Keychain.Key.PIN_ATTEMPTS_REMAINING.name
        whenever(access.load(Keychain.Key.PIN.name)).thenReturn("test-pin".toByteArray())
        var attempts: String? = "1"
        whenever(access.load(counter)).thenAnswer { attempts?.toByteArray() }
        doAnswer {
            val value = it.getArgument<ByteArray>(1).decodeToString()
            if (value == Env.PIN_ATTEMPTS.toString() && attempts == RECOVERY_PIN_EXHAUSTED) {
                error("failed counter reset")
            }
            attempts = value
            Unit
        }.whenever(access).upsert(eq(counter), any())
        doAnswer {
            attempts = null
            Unit
        }.whenever(access).delete(counter)

        assertTrue(sut.validateRecoveryPin("test-pin"))
        assertEquals(null, attempts)
        verify(access).delete(counter)
        assertTrue(sut.validateRecoveryPin("test-pin"))
        assertEquals(Env.PIN_ATTEMPTS.toString(), attempts)
    }

    @Test
    fun `recovery PIN refuses access when counter cleanup cannot be verified`() = test {
        val access = mock<Keychain.BlockingAccess>()
        whenever(keychain.accessBlocking<Boolean>(any())).thenAnswer {
            it.getArgument<Keychain.BlockingAccess.() -> Boolean>(0).invoke(access)
        }
        val counter = Keychain.Key.PIN_ATTEMPTS_REMAINING.name
        whenever(access.load(Keychain.Key.PIN.name)).thenReturn("test-pin".toByteArray())
        whenever(access.load(counter)).thenReturn("1".toByteArray(), RECOVERY_PIN_EXHAUSTED.toByteArray())
        doAnswer {
            check(it.getArgument<ByteArray>(1).decodeToString() == RECOVERY_PIN_EXHAUSTED)
        }.whenever(access).upsert(eq(counter), any())

        assertFalse(sut.validateRecoveryPin("test-pin"))
        verify(access).delete(counter)
        verify(access, times(2)).load(counter)
    }

    @Test
    fun `recovery PIN requires acknowledged attempt persistence`() = test {
        val access = mock<Keychain.BlockingAccess>()
        whenever(keychain.accessBlocking<Boolean>(any())).thenAnswer {
            it.getArgument<Keychain.BlockingAccess.() -> Boolean>(0).invoke(access)
        }
        whenever(access.load(Keychain.Key.PIN.name)).thenReturn("test-pin".toByteArray())
        whenever(access.load(Keychain.Key.PIN_ATTEMPTS_REMAINING.name)).thenReturn("2".toByteArray())
        org.mockito.kotlin.doThrow(IllegalStateException("test storage refused"))
            .whenever(access).upsert(any(), any())
        assertFalse(sut.validateRecoveryPin("test-pin"))
        verify(access).upsert(eq(Keychain.Key.PIN_ATTEMPTS_REMAINING.name), any())
    }

    @Test
    fun `recovery PIN rejects malformed accounting and accepts a persisted valid attempt`() = test {
        val access = mock<Keychain.BlockingAccess>()
        whenever(keychain.accessBlocking<Boolean>(any())).thenAnswer {
            it.getArgument<Keychain.BlockingAccess.() -> Boolean>(0).invoke(access)
        }
        whenever(access.load(Keychain.Key.PIN.name)).thenReturn("test-pin".toByteArray())
        whenever(access.load(Keychain.Key.PIN_ATTEMPTS_REMAINING.name)).thenReturn("broken".toByteArray())
        assertFalse(sut.validateRecoveryPin("test-pin"))
        verify(access, never()).upsert(any(), any())
        whenever(access.load(Keychain.Key.PIN_ATTEMPTS_REMAINING.name)).thenReturn("2".toByteArray())
        assertTrue(sut.validateRecoveryPin("test-pin"))
        val writes = argumentCaptor<ByteArray>()
        verify(access, times(2)).upsert(eq(Keychain.Key.PIN_ATTEMPTS_REMAINING.name), writes.capture())
        assertEquals(listOf("1", Env.PIN_ATTEMPTS.toString()), writes.allValues.map { it.decodeToString() })
    }

    @Test
    fun `a tapped exit notification stays requested until the exit loaded`() = test {
        val loaded = CompletableDeferred<Unit>()
        whenever(sparkExitRepo.state).thenReturn(MutableStateFlow(SparkExitState()))
        whenever(sparkExitRepo.load(anyOrNull())).doSuspendableAnswer {
            loaded.await()
            Result.success(null)
        }
        sut.onSparkExitNotificationTapped()

        val opened = async { sut.onSparkExitOpened() }
        runCurrent()

        // Clearing it earlier recomposes the screen that waits on it, which cancels the open before it navigates.
        assertTrue(sut.isSparkExitRequested.value)
        loaded.complete(Unit)
        assertFalse(opened.await())
        assertFalse(sut.isSparkExitRequested.value)
    }

    @Test
    fun `new USDT action waits for explicit enable and resumes exactly once`() = test {
        usdtEnabled.value = false
        runCurrent()
        var continuations = 0
        sut.requestUsdtEnable { continuations++ }
        assertTrue(sut.showUsdtEnablePrompt)
        assertEquals(0, continuations)
        sut.dismissUsdtEnablePrompt()
        sut.confirmUsdtEnable()
        runCurrent()
        assertEquals(0, continuations)

        whenever(usdtPreferences.setEnabled(true)).doSuspendableAnswer {
            usdtEnabled.value = true
            Result.success(Unit)
        }
        sut.requestUsdtEnable { continuations++ }
        sut.confirmUsdtEnable()
        runCurrent()
        assertEquals(1, continuations)
        assertFalse(sut.showUsdtEnablePrompt)
        sut.confirmUsdtEnable()
        runCurrent()
        assertEquals(1, continuations)
    }

    @Test
    fun `disabled USDT clipboard is ignored while explicit scans can enable and resume`() = test {
        val recipient = "0x18503bD685aF84E6A7bC289898bAa1C3f5d8527E"
        val uri = "ethereum:0xfd086bc7cd5c481dcc9c85ebe478a1c0b69fcbb9@42161/transfer?address=$recipient"
        usdtEnabled.value = false
        runCurrent()
        Mockito.mockStatic(Class.forName("to.bitkit.repositories.UsdtRepoKt")).use { parser ->
            for (input in listOf(recipient, uri)) {
                parser.`when`<Result<UsdtPaymentRequest>> { parseUsdtPaymentRequest(input, UsdtDestination.ARBITRUM) }
                    .thenReturn(Result.success(UsdtPaymentRequest(recipient, 50_000u, 42161u)))
                assertFalse(sut.canDecodeClipboard(input))
                sut.mainScreenEffect.test {
                    sut.onClipboardAutoRead(input)
                    runCurrent()
                    expectNoEvents()
                    sut.onScanResult(input)
                    advanceUntilIdle()
                    assertTrue(sut.showUsdtEnablePrompt)
                    expectNoEvents()
                    sut.dismissUsdtEnablePrompt()
                    runCurrent()
                    expectNoEvents()
                }
            }
            whenever(usdtPreferences.setEnabled(true)).doSuspendableAnswer {
                usdtEnabled.value = true
                Result.success(Unit)
            }
            sut.mainScreenEffect.test {
                sut.onScanResult(uri)
                advanceUntilIdle()
                sut.confirmUsdtEnable()
                advanceUntilIdle()
                assertEquals(MainScreenEffect.Navigate(Routes.UsdtPayment(recipient, "0.05")), awaitItem())
                assertTrue(sut.canDecodeClipboard(uri))
            }
        }
        verify(coreService, never()).decode(any())
    }

    @Test
    fun `USDT opt-out preserves Bitcoin and Lightning clipboard detection`() = test {
        usdtEnabled.value = false
        runCurrent()
        for (input in listOf("bitcoin:bcrt1qtest", "lnbcrt1test")) {
            whenever(coreService.decode(input)).thenReturn(mock())
            assertTrue(sut.canDecodeClipboard(input))
            sut.mainScreenEffect.test {
                sut.onClipboardAutoRead(input)
                assertEquals(MainScreenEffect.ProcessClipboardAutoRead(input), awaitItem())
            }
        }
    }

    @Test
    fun `current toast is hidden only when dev mode and disable all toasts are both on`() = test {
        val toast = Toast(Toast.ToastType.SUCCESS, "Toast", null, true, Toast.VISIBILITY_TIME_DEFAULT, null)
        toastState.value = toast

        settingsData.value = SettingsData(isDevModeEnabled = true, disableAllToasts = true)
        runCurrent()
        assertNull(sut.currentToast.value)

        settingsData.value = SettingsData(isDevModeEnabled = false, disableAllToasts = true)
        runCurrent()
        assertEquals(toast, sut.currentToast.value)

        settingsData.value = SettingsData(isDevModeEnabled = true, disableAllToasts = false)
        runCurrent()
        assertEquals(toast, sut.currentToast.value)
    }

    @Test
    fun `session recovery failure during construction shows a toast`() =
        runTest(StandardTestDispatcher(testDispatcher.scheduler)) {
            sut.viewModelScope.cancel()
            val sessionRestorationFailed = MutableStateFlow(true)
            whenever(pubkyRepo.sessionRestorationFailed).thenReturn(sessionRestorationFailed)
            whenever(context.getString(R.string.profile__session_expired)).thenReturn("Session expired")
            whenever(pubkyRepo.clearSessionRestorationFailed()).thenAnswer {
                sessionRestorationFailed.value = false
            }
            clearInvocations(toastManager)

            withContext(Dispatchers.Default) {
                sut = createViewModel()
            }
            try {
                verify(toastManager).enqueue(
                    check {
                        assertEquals(Toast.ToastType.ERROR, it.type)
                        assertEquals("Session expired", it.title)
                    }
                )
                assertFalse(sessionRestorationFailed.value)
            } finally {
                sut.viewModelScope.cancel()
            }
        }

    private val connectionRecovery: WalletConnectionRecovery = mock()
    private var walletGeneration = 0L

    private fun stubRepositories() {
        whenever { hwRetainedSendRepo.record(any()) }.thenReturn(Result.success(null))
        // The router pays the endpoint of the selected source: Lightning from Spending, on-chain from Savings.
        // Result is an inline class, so a suspend answer returns its value unboxed.
        whenever(connectionRecovery.currentGeneration()).thenAnswer { walletGeneration }
        whenever(connectionRecovery.isCurrentGeneration(anyOrNull())).thenAnswer {
            it.getArgument<Long?>(0) == walletGeneration
        }
        wipeState.value = WipeState.Idle
        whenever(wipeCoordinator.state).thenReturn(wipeState)
        whenever(pinVerifier.canUseBiometrics).thenReturn(flowOf(true))
        whenever(pinVerifier.storedAttempts).thenReturn(flowOf(Env.PIN_ATTEMPTS))
        doReturn({ true }).whenever(pubkyRepo).storedIdentityGuard()
        whenever(currencyRepo.currencyState).thenReturn(MutableStateFlow(CurrencyState()))
        whenever(context.getString(any())).thenReturn("")
        whenever(context.getSystemService(Context.CLIPBOARD_SERVICE)).thenReturn(clipboardManager)
        whenever(connectivityRepo.isOnline).thenReturn(connectivityState)
        whenever(healthRepo.healthState).thenReturn(MutableStateFlow(mock()))
        whenever(lightningRepo.lightningState).thenReturn(lightningState)
        whenever(lightningRepo.isRecoveryMode).thenReturn(isRecoveryMode)
        whenever(lightningRepo.isSparkReady).thenReturn(isSparkReady)
        whenever(lightningRepo.sparkWithdrawalSettlements).thenReturn(sparkWithdrawalSettlements)
        whenever(lightningRepo.nodeEventUpdates).thenReturn(nodeEventUpdates)
        whenever(lightningRepo.sparkAloneChanges)
            .thenAnswer { merge(isSparkAloneReady.map {}, lightningRepo.lightningState.map {}) }
        whenever(lightningRepo.canPayWithSparkAlone(any(), anyOrNull())).thenAnswer {
            isSparkAloneReady.value && !lightningRepo.lightningState.value.nodeLifecycleState.isRunning()
        }
        whenever(lightningRepo.nodeEvents).thenReturn(nodeEventUpdates.map { it.event })
        whenever { lightningRepo.canStillPay(any(), any()) }.thenReturn(false)
        whenever { lightningRepo.isOfEarlierAttempt(any(), any()) }.thenReturn(false)
        whenever(hwWalletRepo.receivedTxs).thenReturn(hwReceivedTxs)
        whenever(hwWalletRepo.wallets).thenReturn(hwWallets)
        whenever(hwWalletRepo.needsPairingCode).thenReturn(needsPairingCode)
        whenever(hwWalletRepo.pairingCodeRequestId).thenReturn(pairingCodeRequestId)
        whenever(coreService.activity).thenReturn(activityService)
        whenever(walletRepo.balanceState).thenReturn(balanceState)
        whenever(walletRepo.walletState).thenReturn(walletState)
        whenever(walletRepo.getBolt11()).thenAnswer { walletState.value.bolt11 }
        whenever(walletRepo.getOnchainAddress()).thenAnswer { walletState.value.onchainAddress }
        whenever(walletRepo.walletExists()).thenReturn(true)
        whenever(backupRepo.isRestoring).thenReturn(MutableStateFlow(false))
        whenever { backupRepo.hasPendingWalletRestore() }.thenAnswer { keychain.hasPendingWalletRestore() }
        stubSettingsStore()
        whenever(cacheStore.data).thenReturn(flowOf(AppCacheData()))
        whenever { quickPayRepo.canApply(any<ULong>()) }.thenReturn(Result.success(false))
        whenever { quickPayRepo.hasOpen(any()) }.thenReturn(false)
        whenever(quickPayRepo.unhandledFailures).thenReturn(quickPayUnhandledFailures)
        whenever {
            quickPayRepo.signalCompletion(anyOrNull(), anyOrNull(), any(), anyOrNull(), anyOrNull())
        }.thenReturn(QuickPayCompletionOutcome.None)
        whenever { activityRepo.findActivityByPaymentId(any(), any(), any(), any()) }
            .thenReturn(Result.failure(Exception("activity not found")))
        whenever { activityRepo.getActivity(any(), any()) }.thenReturn(Result.success(null))
        whenever(transferRepo.activeTransfers).thenReturn(flowOf(emptyList()))
        whenever(blocktankRepo.blocktankState).thenReturn(MutableStateFlow(BlocktankState()))
        whenever { blocktankRepo.refreshInfo() }.thenReturn(Result.success(Unit))
        whenever(timedSheetManager.currentSheet).thenReturn(timedSheetType)
        whenever(migrationService.isShowingMigrationLoading).thenReturn(MutableStateFlow(false))
        whenever { migrationService.needsPostMigrationSync() }.thenReturn(false)
        whenever { migrationService.isMigrationChecked() }.thenReturn(true)
        whenever(migrationService.isRestoringFromRNRemoteBackup).thenReturn(MutableStateFlow(false))
        whenever { lightningRepo.hasAdditionalWallets() }.thenReturn(Result.success(false))
        whenever { widgetsRepo.refreshEnabledWidgets() }.thenReturn(Unit)
        whenever(pubkyRepo.sessionRestorationFailed).thenReturn(MutableStateFlow(false))
        whenever(pubkyRepo.adoptedSourceLost).thenReturn(adoptedSourceLost)
        whenever(pubkyRepo.contactImportFailure).thenReturn(contactImportFailure)
        whenever(pubkyRepo.publicKey).thenReturn(pubkyPublicKey)
        whenever(pubkyRepo.contacts).thenReturn(MutableStateFlow(persistentListOf()))
        whenever(pubkyRepo.namedContacts).thenReturn(namedContacts)
        whenever(pubkyRepo.signIn).thenReturn(pubkySignIn)
        whenever(pubkyRepo.backupStateVersion).thenReturn(pubkyBackupStateVersion)
        whenever(pubkyRepo.identityRefreshVersion).thenReturn(MutableStateFlow(0L))
        whenever(pubkyRepo.isRestoringSession).thenReturn(isRestoringPubkySession)
        whenever(pubkyRepo.currentSignIn()).thenAnswer { pubkyPublicKey.value?.let { PubkySignIn(it, 0L) } }
        whenever(pubkyRepo.isCurrent(any())).thenAnswer {
            pubkyPublicKey.value == it.getArgument<PubkySignIn>(0).publicKey
        }
        whenever(pubkyRepo.contactsLoadVersion).thenReturn(pubkyContactsLoadVersion)
        whenever { pubkyRepo.importLegacyContacts() }.thenReturn(true)
        whenever(pubkyRepo.legacyEndedPlans).thenReturn(legacyEndedPlans)
        whenever { pubkyRepo.importShopContacts() }.thenReturn(Result.success(Unit))
        whenever { pubkyRepo.republishIdentityIfNeeded() }.thenReturn(Result.success(Unit))
        whenever { pubkyRepo.hasIdentity() }.thenAnswer { pubkyPublicKey.value != null }
        whenever { pubkyRepo.awaitIdentityReady() }.thenAnswer {
            if (pubkyPublicKey.value != null) PubkyIdentityReadiness.Ready else PubkyIdentityReadiness.Missing
        }
        whenever(usdtRepo.state).thenReturn(usdtState)
        whenever { usdtRepo.refresh(any(), any()) }.thenReturn(Result.success(Unit))
        whenever {
            lightningRepo.payInvoiceRecheckedAtSubmission(any(), anyOrNull(), anyOrNull(), anyOrNull(), any(), any())
        }
            .doSuspendableAnswer {
                val check = it.getArgument<suspend (LightningRail) -> Boolean>(5)
                when {
                    !check(LightningRail.Ldk) -> Result.failure(PaymentAbortedBeforeSend())
                    !check(LightningRail.Ldk) -> Result.failure(ServiceError.PaymentStoppedAtSubmission())
                    else -> lightningRepo.payInvoice(it.getArgument(0), it.getArgument<ULong?>(1))
                }
            }
        whenever { lightningRepo.payInvoice(any(), anyOrNull(), anyOrNull(), any()) }.doSuspendableAnswer {
            if (it.getArgument<suspend () -> Boolean>(3)()) {
                lightningRepo.payInvoice(it.getArgument(0), it.getArgument<ULong?>(1))
            } else {
                Result.failure(PaymentAbortedBeforeSend())
            }
        }
        whenever { activityRepo.setContact(any(), any(), any(), any()) }.thenReturn(Result.success(Unit))
        whenever { notifyPaymentReceivedHandler(any()) }
            .thenReturn(Result.success(NotifyPaymentReceived.Result.Skip))
        whenever { notifyPaymentReceivedHandler.present(any(), any(), any()) }.thenAnswer {
            val canPresent = it.getArgument<() -> Boolean>(1)
            if (!canPresent()) {
                false
            } else {
                it.getArgument<() -> Unit>(2).invoke()
                true
            }
        }
        whenever(currencyRepo.convertSatsToFiat(any(), anyOrNull()))
            .thenReturn(Result.failure(Exception("not mocked")))
        whenever { lightningRepo.calculateTotalFee(any(), anyOrNull(), any(), anyOrNull(), anyOrNull(), any()) }
            .thenReturn(Result.success(100uL))
        whenever { lightningRepo.calculateTotalFeeAtRate(any(), any(), any(), anyOrNull()) }
            .thenReturn(Result.success(100uL))
        whenever { lightningRepo.getFeeRateForSpeed(any(), anyOrNull()) }
            .thenReturn(Result.success(2u))
        whenever(lightningRepo.canSend(any())).thenReturn(true)
        whenever { lightningRepo.estimateRoutingFees(any()) }.thenReturn(Result.failure(AppError("No route")))
        whenever { lightningRepo.estimateRoutingFeesForAmount(any(), any()) }
            .thenReturn(Result.failure(AppError("No route")))
        whenever(toastManager.currentToast).thenReturn(toastState)
    }

    private fun stubSettingsStore() {
        whenever(settingsStore.data).thenReturn(settingsData)
        whenever(settingsStore.isPaykitEnabled).thenReturn(isPaykitEnabled)
        whenever(settingsStore.isPaykitSwitchOn).thenReturn(isPaykitSwitchOn)
        whenever(settingsStore.areAllowancesEnabled).thenReturn(MutableStateFlow(true))
        whenever(pendingPaymentRepo.endedByPaykit).thenReturn(MutableSharedFlow())
        whenever { settingsStore.update(any()) }.thenAnswer {
            val transform = it.getArgument<(SettingsData) -> SettingsData>(0)
            settingsData.value = transform(settingsData.value)
            Unit
        }
    }

    private fun createViewModel(
        context: Context = this.context,
        timedSheetManagerProvider: (CoroutineScope) -> TimedSheetManager = { timedSheetManager },
        usdtSheet: UsdtTimedSheet = UsdtTimedSheet(settingsStore),
        backupSheet: BackupTimedSheet = mock { on { type } doReturn TimedSheetType.BACKUP },
        receiveHandler: NotifyPaymentReceivedHandler = notifyPaymentReceivedHandler,
        pendingPaymentRepo: PendingPaymentRepo = this.pendingPaymentRepo,
    ) = AppViewModel(
        connectivityRepo = connectivityRepo,
        healthRepo = healthRepo,
        toastManagerProvider = { toastManager },
        timedSheetManagerProvider = timedSheetManagerProvider,

        context = context,
        bgDispatcher = testDispatcher,
        keychain = keychain,
        connectionRecovery = connectionRecovery,
        pinVerifier = pinVerifier,
        wipeCoordinator = wipeCoordinator,
        lightningRepo = lightningRepo,
        pendingPaymentRepo = pendingPaymentRepo,
        walletRepo = walletRepo,
        hwWalletRepo = hwWalletRepo,
        hwRetainedSendRepo = hwRetainedSendRepo,
        backupRepo = backupRepo,
        settingsStore = settingsStore,
        currencyRepo = currencyRepo,
        activityRepo = activityRepo,
        preActivityMetadataRepo = preActivityMetadataRepo,
        blocktankRepo = blocktankRepo,
        appUpdaterService = appUpdaterService,
        notifyPaymentReceivedHandler = receiveHandler,
        cacheStore = cacheStore,
        quickPayRepo = quickPayRepo,
        transferRepo = transferRepo,
        migrationService = migrationService,
        coreService = coreService,
        nodeServiceFgState = nodeServiceFgState,
        usdtRepo = usdtRepo,
        samRockRepo = samRockRepo,
        appUpdateSheet = mock { on { type } doReturn TimedSheetType.APP_UPDATE },
        contactRestartSheet = contactRestartSheet,
        backupSheet = backupSheet,
        quickPaySheet = mock { on { type } doReturn TimedSheetType.QUICK_PAY },
        nfcSheet = mock { on { type } doReturn TimedSheetType.NFC },
        notificationsSheet = mock { on { type } doReturn TimedSheetType.NOTIFICATIONS },
        usdtSheet = usdtSheet,

        usdtPreferences = usdtPreferences,
        highBalanceSheet = mock { on { type } doReturn TimedSheetType.HIGH_BALANCE },
        watchPairSheet = watchPairSheet,
        watchInstallSheet = mock { on { type } doReturn TimedSheetType.WATCH_INSTALL },
        formatMoneyValue = formatMoneyValue,
        widgetsRepo = widgetsRepo,
        wakeRepo = wakeRepo,
        pubkyRepo = pubkyRepo,
        sparkExitRepo = sparkExitRepo,
        paymentRequestPresenter = paymentRequestPresenter,
        paykitWalletService = paykitWalletService,
        paykitRequests = paykitRequests,
        paykitRails = paykitRails,
        paykitSavingsRetry = paykitSavingsRetry,
        paykitAppsRepo = paykitAppsRepo,
        walletAllowances = walletAllowances,
        automaticPayments = automaticPayments,
        clock = object : Clock {
            override fun now() = readClock()
        },
    )

    private suspend fun emitNodeEvent(
        event: Event,
        settledReceiveInvoice: SettledReceiveInvoice? = null,
        settledReceiveAddress: SettledReceiveAddress? = null,
        isOfSpark: Boolean = false,
    ) {
        nodeEventUpdates.emit(
            NodeEventUpdate(
                event = event,
                settledReceiveInvoice = settledReceiveInvoice,
                settledReceiveAddress = settledReceiveAddress,
                isOfSpark = isOfSpark,
            ),
        )
    }

    @Test
    fun `onUsbDeviceAttached forwards to the hardware wallet repo`() = test {
        sut.onUsbDeviceAttached()

        verify(hwWalletRepo).onTransportRestored(TransportType.USB)
    }

    @Test
    fun `onHomeResumed forwards app foreground to the hardware wallet repo`() = test {
        sut.onHomeResumed()

        verify(hwWalletRepo).onAppForegrounded()
    }

    @Test
    fun `a sent toast reaches the queue with its replace key`() = test {
        val progressToast = Toast(
            type = Toast.ToastType.INFO,
            title = "Applying changes",
            autoHide = false,
            replaceKey = "AddressType",
        )
        clearInvocations(toastManager)

        sut.toast(progressToast)

        verify(toastManager).enqueue(progressToast)
    }

    @Test
    fun `critical update is required for a newer critical build`() = test {
        whenever(appUpdaterService.getReleaseInfo()).thenReturn(releaseInfo(BuildConfig.VERSION_CODE + 1, true))

        sut.checkCriticalAppUpdate(isDebug = false)

        assertTrue(sut.isCriticalUpdateRequired.value)
    }

    @Test
    fun `critical update is not required for a newer non-critical build`() = test {
        whenever(appUpdaterService.getReleaseInfo()).thenReturn(releaseInfo(BuildConfig.VERSION_CODE + 1, false))

        sut.checkCriticalAppUpdate(isDebug = false)

        assertFalse(sut.isCriticalUpdateRequired.value)
    }

    @Test
    fun `critical update is not required for the same critical build`() = test {
        whenever(appUpdaterService.getReleaseInfo()).thenReturn(releaseInfo(BuildConfig.VERSION_CODE, true))

        sut.checkCriticalAppUpdate(isDebug = false)

        assertFalse(sut.isCriticalUpdateRequired.value)
    }

    @Test
    fun `critical update is not required when fetching release info fails`() = test {
        whenever(appUpdaterService.getReleaseInfo()).thenThrow(RuntimeException("Network error"))

        sut.checkCriticalAppUpdate(isDebug = false)

        assertFalse(sut.isCriticalUpdateRequired.value)
    }

    @Test
    fun `cancelled update check cannot gate the app after the response arrives`() = test {
        val response = CompletableDeferred<ReleaseInfoDTO>()
        whenever(appUpdaterService.getReleaseInfo()).doSuspendableAnswer { response.await() }
        val check = launch { sut.checkCriticalAppUpdate(isDebug = false) }
        runCurrent()
        verifyBlocking(appUpdaterService) { getReleaseInfo() }
        check.cancelAndJoin()
        response.complete(releaseInfo(BuildConfig.VERSION_CODE + 1, true))
        runCurrent()
        assertFalse(sut.isCriticalUpdateRequired.value)
    }

    @Test
    fun `critical update clears an already showing transaction sheet`() = test {
        val details = NewTransactionSheetDetails(
            type = NewTransactionSheetType.LIGHTNING,
            direction = NewTransactionSheetDirection.RECEIVED,
            paymentHashOrTxId = "payment-hash",
            sats = 1L,
        )
        sut.showTransactionSheet(details)
        runCurrent()
        assertEquals(details, sut.transactionSheet.value)
        whenever(appUpdaterService.getReleaseInfo()).thenReturn(releaseInfo(BuildConfig.VERSION_CODE + 1, true))

        sut.checkCriticalAppUpdate(isDebug = false)

        assertEquals(NewTransactionSheetDetails.EMPTY, sut.transactionSheet.value)
    }

    @Test
    fun `transaction sheet is blocked while a critical update is required`() = test {
        whenever(appUpdaterService.getReleaseInfo()).thenReturn(releaseInfo(BuildConfig.VERSION_CODE + 1, true))
        sut.checkCriticalAppUpdate(isDebug = false)
        assertTrue(sut.isCriticalUpdateRequired.value)

        sut.showTransactionSheet(
            NewTransactionSheetDetails(
                type = NewTransactionSheetType.ONCHAIN,
                direction = NewTransactionSheetDirection.RECEIVED,
                paymentHashOrTxId = "txid",
                sats = 1L,
            ),
        )
        runCurrent()

        assertEquals(NewTransactionSheetDetails.EMPTY, sut.transactionSheet.value)
    }

    @Test
    fun `receipt is consumed only when the transaction sheet can be presented`() = test {
        val details = NewTransactionSheetDetails(
            type = NewTransactionSheetType.ONCHAIN,
            direction = NewTransactionSheetDirection.RECEIVED,
            usdtAmount = 1_000_000u,
            usdtTransferId = "receipt",
        )
        var consumed = 0
        sut.enabledTransactionSheet(false)
        sut.showTransactionSheet(details) {
            consumed++
            true
        }.join()
        assertEquals(0, consumed)
        assertEquals(NewTransactionSheetDetails.EMPTY, sut.transactionSheet.value)
        sut.enabledTransactionSheet(true)
        sut.showTransactionSheet(details) { false }.join()
        assertEquals(NewTransactionSheetDetails.EMPTY, sut.transactionSheet.value)
        sut.showTransactionSheet(details) {
            consumed++
            true
        }.join()
        assertEquals(1, consumed)
        assertEquals(details, sut.transactionSheet.value)
    }

    @Test
    fun `critical update check is skipped in debug builds`() = test {
        whenever(appUpdaterService.getReleaseInfo()).thenReturn(releaseInfo(BuildConfig.VERSION_CODE + 1, true))
        clearInvocations(appUpdaterService)

        sut.checkCriticalAppUpdate(isDebug = true)

        assertFalse(sut.isCriticalUpdateRequired.value)
        verify(appUpdaterService, never()).getReleaseInfo()
    }

    @Test
    fun `hardware received tx details navigate directly to hardware activity`() = test {
        val txId = "hardware-tx"

        sut.mainScreenEffect.test {
            advanceUntilIdle()
            hwReceivedTxs.emit(HwWalletReceivedTx(txid = txId, sats = 21uL, walletId = "hardware-wallet"))
            advanceUntilIdle()

            assertEquals(txId, sut.transactionSheet.value.activityId)
            sut.onClickActivityDetail()

            assertEquals(
                MainScreenEffect.Navigate(Routes.ActivityDetail(txId, "hardware-wallet")),
                awaitItem(),
            )
        }
        verify(activityRepo, never()).findActivityByPaymentId(any(), any(), any(), any())
    }

    @Test
    fun `pairing code request shows and hides the pair device sheet`() = test {
        needsPairingCode.value = true
        pairingCodeRequestId.value = 1L
        advanceUntilIdle()

        assertEquals(Sheet.Hardware(route = HardwareRoute.PairCode(1L)), sut.currentSheet.value)

        needsPairingCode.value = false
        pairingCodeRequestId.value = null
        advanceUntilIdle()

        assertNull(sut.currentSheet.value)
    }

    @Test
    fun `new app-wide pairing request replaces the stale pair code route`() = test {
        needsPairingCode.value = true
        pairingCodeRequestId.value = 1L
        advanceUntilIdle()

        pairingCodeRequestId.value = 2L
        advanceUntilIdle()

        assertEquals(Sheet.Hardware(route = HardwareRoute.PairCode(2L)), sut.currentSheet.value)
    }

    @Test
    fun `pairing code request does not interrupt a high priority sheet`() = test {
        sut.showSheet(Sheet.Pin())
        advanceUntilIdle()

        needsPairingCode.value = true
        pairingCodeRequestId.value = 1L
        advanceUntilIdle()

        assertEquals(Sheet.Pin(), sut.currentSheet.value)
    }

    @Test
    fun `pairing code request shows after high priority sheet closes`() = test {
        sut.showSheet(Sheet.Pin())
        advanceUntilIdle()

        needsPairingCode.value = true
        pairingCodeRequestId.value = 1L
        advanceUntilIdle()

        sut.hideSheet()
        advanceUntilIdle()

        assertEquals(Sheet.Hardware(route = HardwareRoute.PairCode(1L)), sut.currentSheet.value)
    }

    @Test
    fun `submitPairingCode forwards to the hardware wallet repo`() = test {
        sut.submitPairingCode("123456")

        verify(hwWalletRepo).submitPairingCode("123456")
    }

    @Test
    fun `cancelPairingCode forwards to the hardware wallet repo`() = test {
        sut.cancelPairingCode()

        verify(hwWalletRepo).cancelPairingCode()
    }

    @Test
    fun `amount Spark can pay is valid above a stale spending limit`() = test {
        // The cached limit is only re-derived once the node runs, so it can trail Spark's balance
        balanceState.value = BalanceState(maxSendLightningSats = 1_000u)
        whenever(lightningRepo.canSendWithSpark(5_000u)).thenReturn(true)
        whenever(lightningRepo.canSend(5_000u)).thenReturn(true)
        setSendState(SendUiState(payMethod = SendMethod.LIGHTNING))

        sut.setSendEvent(SendEvent.AmountChange(5_000u))
        advanceUntilIdle()

        assertTrue(sut.sendUiState.value.isAmountInputValid)
    }

    @Test
    fun `canSwitchWallet is false when not unified`() = test {
        sut.setSendEvent(SendEvent.AmountChange(1000u))
        advanceUntilIdle()

        assertFalse(sut.sendUiState.value.canSwitchWallet)
    }

    @Test
    fun `canSwitchWallet is false when amount is zero`() = test {
        setUnifiedState(amount = 0u)
        advanceUntilIdle()

        assertFalse(sut.sendUiState.value.canSwitchWallet)
    }

    @Test
    fun `scan SamRock setup opens BTCPay connection sheet without core decode`() = test {
        sut.onScanResult(
            "https://btcpay.example.com/plugins/store/samrock/protocol?setup=btc-chain&otp=secret"
        )
        advanceUntilIdle()

        val sheet = sut.currentSheet.value
        assertTrue(sheet is Sheet.BTCPayConnection)
        assertEquals("secret", sheet.setup.otp)
        verify(coreService, never()).decode(any())
    }

    @Test
    fun `scan lightning-only SamRock setup shows unsupported toast without sheet`() = test {
        sut.onScanResult(
            "https://btcpay.example.com/plugins/store/samrock/protocol?setup=btc-ln&otp=secret"
        )
        advanceUntilIdle()

        assertNull(sut.currentSheet.value)
        verify(toastManager).enqueue(
            check {
                assertEquals("BTCPayUnsupportedToast", it.testTag)
            }
        )
        verify(coreService, never()).decode(any())
    }

    @Test
    fun `nfc tag launch hands a bip 321 request without an address to the decoder`() = test {
        val bolt11 = "lnbcrt1nfctap"
        stubLightningScan(bolt11 = bolt11, amountSats = 500u)
        sut.setIsAuthenticated(true)

        sut.handleDeeplinkIntent(nfcTagIntent("bitcoin:?lightning=$bolt11"))
        advanceUntilIdle()

        val decoded = argumentCaptor<String>()
        verify(coreService, atLeastOnce()).decode(decoded.capture())
        assertTrue(decoded.allValues.contains("bitcoin:?lightning=$bolt11"), decoded.allValues.toString())
    }

    @Test
    fun `nfc tag launch with a required parameter shows the nfc error without decoding`() = test {
        sut.setIsAuthenticated(true)

        sut.handleDeeplinkIntent(nfcTagIntent("bitcoin:$REGTEST_ADDRESS?amount=0.001&req-pop=callback%3a"))
        advanceUntilIdle()

        verify(coreService, never()).decode(any())
        verify(toastManager).enqueue(check { assertEquals(Toast.ToastType.ERROR, it.type) })
        assertNull(sut.currentSheet.value)
    }

    @Test
    fun `a return from pubky ring goes to its sign-in, never to the scanner`() = test {
        val link = "bitkit://paykit-ring/error?nonce=1&errorCode=AUTH_FAILED"
        val uri = mock<Uri> { on { toString() }.thenReturn(link) }
        val intent = mock<Intent> {
            on { action }.thenReturn(Intent.ACTION_VIEW)
            on { data }.thenReturn(uri)
        }

        sut.handleDeeplinkIntent(intent)
        advanceUntilIdle()

        verify(pubkyRepo).onRingReturn(link)
        verify(coreService, never()).decode(any())
        assertNull(sut.currentSheet.value)
    }

    @Test
    fun `a shop ring approved opens its sheet, which is left alone when it is open`() = test {
        stubShopSeller()
        val shopLink = "pubkyauth://signin_grant?secret=a"
        val ready = PaykitRingShopEnding.entries.filter { PaykitRingShopAnswer(shopLink, it).isReady }
        assertEquals(3, ready.size)
        for (ending in ready) {
            sut.hideSheet()
            whenever(pubkyRepo.onRingReturn(any())).thenReturn(PaykitRingShopAnswer(shopLink, ending))

            sut.handleDeeplinkIntent(ringReturnIntent())
            advanceUntilIdle()
            val sheet = sut.currentSheet.value
            assertEquals(Sheet.PubkyAuth(shopLink), sheet)

            sut.handleDeeplinkIntent(ringReturnIntent())
            advanceUntilIdle()
            assertSame(sheet, sut.currentSheet.value)
        }
        verify(toastManager, never()).enqueue(any())
    }

    @Test
    fun `a shop ring didn't approve opens nothing and says what to do, unless the user cancelled`() = test {
        whenever(context.getString(R.string.authorized_apps__try_again)).thenReturn("Try again")
        whenever(context.getString(R.string.profile__auth_approval_service_sign_in_again)).thenReturn("Start again")
        whenever(context.getString(R.string.pubky_auth__service_label_taken)).thenReturn("Disconnect the other")
        val messages = mapOf(
            PaykitRingShopEnding.CANCELLED to null,
            PaykitRingShopEnding.FAILED to "Try again",
            PaykitRingShopEnding.REFUSED to "Start again",
            PaykitRingShopEnding.LABEL_TAKEN to "Disconnect the other",
            PaykitRingShopEnding.TIMED_OUT to "Start again",
        )
        for ((ending, message) in messages) {
            clearInvocations(toastManager)
            whenever(pubkyRepo.onRingReturn(any())).thenReturn(PaykitRingShopAnswer("pubkyauth://a", ending))

            sut.handleDeeplinkIntent(ringReturnIntent())
            advanceUntilIdle()

            assertNull(sut.currentSheet.value)
            val toasts = if (message == null) never() else times(1)
            verify(toastManager, toasts).enqueue(check { assertEquals(message, it.description) })
        }
    }

    @Test
    fun `how a shop's approval ended is told once the app is unlocked, and only its last word`() = test {
        whenever(context.getString(R.string.profile__auth_approval_authorizing)).thenReturn("Authorizing")
        whenever(context.getString(R.string.profile__auth_approval_success)).thenReturn("Authorized")
        advanceUntilIdle()
        sut.setIsAuthenticated(false)

        AppApprovalOutcome.PENDING.showToast(context)
        AppApprovalOutcome.COMPLETED.showToast(context)
        ToastEventBus.send(type = Toast.ToastType.INFO, title = "Any other")
        advanceUntilIdle()
        verify(toastManager).enqueue(check { assertEquals("Any other", it.title) })

        clearInvocations(toastManager)
        sut.setIsAuthenticated(true)
        advanceUntilIdle()
        verify(toastManager).enqueue(check { assertEquals("Authorized", it.title) })
    }

    @Test
    fun `a call refused as another phone goes on has the open wallet asked, whichever screen told of it`() = test {
        val paused = pausedWalletError()
        whenever(context.getString(R.string.subscriptions__phone_paused_title)).thenReturn("Paused")
        advanceUntilIdle()

        ToastEventBus.send(type = Toast.ToastType.ERROR, title = "Any other")
        sut.toast(AppError("Any other"))
        advanceUntilIdle()
        verify(paykitWalletService, never()).onPauseTold()

        ToastEventBus.sendPaused(paused, context)
        advanceUntilIdle()
        verify(paykitWalletService).onPauseTold()

        sut.toast(paused)
        verify(paykitWalletService, times(2)).onPauseTold()
    }

    @Test
    fun `the open sheet of a shop's link that is used up closes, and any other sheet stays`() = test {
        stubShopSeller()
        val sheet = Sheet.PubkyAuth("pubkyauth://signin_grant?secret=a")
        val shownAfter = mapOf(
            PaykitRingShopEnding.CANCELLED to sheet,
            PaykitRingShopEnding.FAILED to sheet,
            PaykitRingShopEnding.REFUSED to null,
            PaykitRingShopEnding.LABEL_TAKEN to null,
            PaykitRingShopEnding.TIMED_OUT to null,
        )
        for ((ending, shown) in shownAfter) {
            sut.showSheet(sheet)
            advanceUntilIdle()
            whenever(pubkyRepo.onRingReturn(any())).thenReturn(PaykitRingShopAnswer("pubkyauth://other", ending))
            sut.handleDeeplinkIntent(ringReturnIntent())
            advanceUntilIdle()
            assertEquals(sheet, sut.currentSheet.value)

            whenever(pubkyRepo.onRingReturn(any())).thenReturn(PaykitRingShopAnswer(sheet.authUrl, ending))
            sut.handleDeeplinkIntent(ringReturnIntent())
            advanceUntilIdle()
            assertEquals(shown, sut.currentSheet.value)
        }
    }

    @Test
    fun `a shop ring approved before bitkit ended opens its sheet once bitkit is unlocked`() = test {
        stubShopSeller()
        val shopLink = "pubkyauth://signin_grant?secret=a"
        whenever(pubkyRepo.resumeRingShop())
            .thenReturn(PaykitRingShopAnswer(shopLink, PaykitRingShopEnding.APPROVED))

        sut = createViewModel()
        whenever(pubkyRepo.onRingReturn(any()))
            .thenReturn(PaykitRingShopAnswer(shopLink, PaykitRingShopEnding.APPROVED))
        sut.handleDeeplinkIntent(ringReturnIntent())
        advanceTimeBy(100)
        assertNull(sut.currentSheet.value)

        sut.setIsAuthenticated(true)
        advanceUntilIdle()

        assertEquals(Sheet.PubkyAuth(shopLink), sut.currentSheet.value)
    }

    @Test
    fun `a shop's sheet stays open under the lock that comes up on the way to ring`() = test {
        stubShopSeller()
        val shopLink = "pubkyauth://signin_grant?secret=a"
        whenever(pubkyRepo.onRingReturn(any()))
            .thenReturn(PaykitRingShopAnswer(shopLink, PaykitRingShopEnding.APPROVED))
        settingsData.value = SettingsData(isPinEnabled = true)
        advanceUntilIdle()
        sut.setIsAuthenticated(true)
        sut.showSheet(Sheet.PubkyAuth(shopLink))
        advanceUntilIdle()
        val sheet = sut.currentSheet.value

        sut.lockOnBackground()
        sut.handleDeeplinkIntent(ringReturnIntent())
        advanceUntilIdle()
        assertFalse(sut.isAuthenticated.value)
        assertSame(sheet, sut.currentSheet.value)

        sut.setIsAuthenticated(true)
        advanceUntilIdle()
        assertSame(sheet, sut.currentSheet.value)
        assertEquals(Sheet.PubkyAuth(shopLink), sheet)
    }

    private suspend fun stubShopSeller() {
        enablePaykitUi()
        pubkyPublicKey.value = testPublicKey
        whenever(pubkyRepo.hasSecretKey()).thenReturn(true)
    }

    private fun ringReturnIntent(): Intent {
        val uri = mock<Uri> { on { toString() }.thenReturn("bitkit://paykit-ring/success?nonce=1") }
        return mock<Intent> {
            on { action }.thenReturn(Intent.ACTION_VIEW)
            on { data }.thenReturn(uri)
        }
    }

    @Test
    fun `Bitkit SamRock deeplink opens BTCPay connection sheet without core decode`() = test {
        sut.handleDeeplinkIntent(samRockIntent(samRockDeepLink(SAMROCK_SETUP_URL)))
        advanceUntilIdle()

        val sheet = sut.currentSheet.value
        assertTrue(sheet is Sheet.BTCPayConnection)
        assertEquals("secret", sheet.setup.otp)
        verify(coreService, never()).decode(any())
    }

    @Test
    fun `Bitkit SamRock deeplink containing recovery mode text opens BTCPay sheet`() = test {
        sut.handleDeeplinkIntent(
            samRockIntent(
                samRockDeepLink(
                    "https://btcpay.example.com/plugins/store/samrock/protocol?setup=btc-chain&otp=recovery-mode"
                )
            )
        )
        advanceUntilIdle()

        val sheet = sut.currentSheet.value
        assertTrue(sheet is Sheet.BTCPayConnection)
        assertEquals("recovery-mode", sheet.setup.otp)
        verify(lightningRepo, never()).setRecoveryMode(true)
        verify(coreService, never()).decode(any())
    }

    @Test
    fun `screen namespace recovery-mode never enables recovery mode`() = test {
        settingsData.value = SettingsData(isDevModeEnabled = true)

        sut.handleDeeplinkIntent(screenIntent("recovery-mode"))
        advanceUntilIdle()

        verify(lightningRepo, never()).setRecoveryMode(true)
    }

    @Test
    fun `legacy recovery-mode deeplink still enables recovery mode`() = test {
        sut.handleDeeplinkIntent(legacyRecoveryModeIntent())
        advanceUntilIdle()

        verify(lightningRepo).setRecoveryMode(true)
    }

    @Test
    fun `screen deeplink is dropped when dev mode is off`() = test {
        settingsData.value = SettingsData(isDevModeEnabled = false)

        sut.handleDeeplinkIntent(screenIntent("settings"))
        advanceUntilIdle()

        assertNull(sut.pendingScreenDeepLink.value)
    }

    @Test
    fun `screen deeplink is held for replay only on debug when dev mode is on`() = test {
        settingsData.value = SettingsData(isDevModeEnabled = true)

        sut.handleDeeplinkIntent(screenIntent("settings"))
        advanceUntilIdle()

        if (ScreenDeepLinks.isEnabled) {
            assertNotNull(sut.pendingScreenDeepLink.value)
        } else {
            assertNull(sut.pendingScreenDeepLink.value)
        }
    }

    @Test
    fun `public http Bitkit SamRock deeplink shows setup error without core decode`() = test {
        sut.handleDeeplinkIntent(
            samRockIntent(
                samRockDeepLink(
                    "http://btcpay.example.com/plugins/store/samrock/protocol?setup=btc-chain&otp=secret"
                )
            )
        )
        advanceUntilIdle()

        assertNull(sut.currentSheet.value)
        verify(toastManager).enqueue(
            check {
                assertEquals("BTCPayInvalidSetupToast", it.testTag)
            }
        )
        verify(coreService, never()).decode(any())
    }

    @Test
    fun `unsupported Bitkit SamRock deeplink shows unsupported toast without sheet`() = test {
        sut.handleDeeplinkIntent(
            samRockIntent(
                samRockDeepLink(
                    "https://btcpay.example.com/plugins/store/samrock/protocol?setup=btcln&otp=secret"
                )
            )
        )
        advanceUntilIdle()

        assertNull(sut.currentSheet.value)
        verify(toastManager).enqueue(
            check {
                assertEquals("BTCPayUnsupportedToast", it.testTag)
            }
        )
        verify(coreService, never()).decode(any())
    }

    @Test
    fun `Bitkit SamRock deeplink is ignored when wallet does not exist`() = test {
        whenever(walletRepo.walletExists()).thenReturn(false)

        sut.handleDeeplinkIntent(samRockIntent(samRockDeepLink(SAMROCK_SETUP_URL)))
        advanceUntilIdle()

        assertNull(sut.currentSheet.value)
        verify(coreService, never()).decode(any())
        verify(toastManager, never()).enqueue(any())
    }

    @Test
    fun `slow recovery reads yield Main and withhold send until clear`() = test {
        whenever(coreService.validateBitcoinAddress(REGTEST_ADDRESS)).thenReturn(
            ValidationResult(REGTEST_ADDRESS, NetworkType.REGTEST, AddressType.P2WPKH),
        )
        balanceState.value = BalanceState(maxSendOnchainSats = 100_000u)
        sut.setIsAuthenticated(true)
        val input = "bitcoin:$REGTEST_ADDRESS?amount=0.0001"
        whenever(coreService.decode(input)).thenReturn(
            Scanner.OnChain(OnChainInvoice(REGTEST_ADDRESS, 10_000u, null, null, null)),
        )
        for (outcome in listOf(Result.success(false), Result.success(true), Result.failure(AppError("Unavailable")))) {
            sut.hideSheet()
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            whenever(backupRepo.hasPendingWalletRestore()).doSuspendableAnswer {
                entered.complete(Unit)
                release.await()
                outcome.getOrThrow()
            }
            clearInvocations(blocktankRepo)

            sut.onScanResult(input)
            runCurrent()

            assertTrue(entered.isCompleted)
            var mainProgressed = false
            launch(Dispatchers.Main) { mainProgressed = true }
            runCurrent()
            assertTrue(mainProgressed)
            assertNull(sut.currentSheet.value)
            verify(blocktankRepo, never()).refreshInfo()

            release.complete(Unit)
            advanceUntilIdle()

            if (outcome.getOrNull() == false) {
                assertTrue(sut.currentSheet.value is Sheet.Send)
            } else {
                assertNull(sut.currentSheet.value)
                verify(blocktankRepo, never()).refreshInfo()
            }
        }
    }

    @Test
    fun `wallet replacement during recovery read refuses send initialization`() = test {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        whenever(backupRepo.hasPendingWalletRestore()).doSuspendableAnswer {
            entered.complete(Unit)
            release.await()
            false
        }
        clearInvocations(blocktankRepo)
        val before = sut.sendUiState.value
        val reset = async { sut.resetSendState() }
        runCurrent()
        assertTrue(entered.isCompleted)

        walletGeneration++
        release.complete(Unit)

        assertFalse(reset.await())
        assertEquals(before, sut.sendUiState.value)
        verify(blocktankRepo, never()).refreshInfo()
    }

    @Test
    fun `cancelling a recovery read prevents send initialization`() = test {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        whenever(backupRepo.hasPendingWalletRestore()).doSuspendableAnswer {
            entered.complete(Unit)
            release.await()
            false
        }
        clearInvocations(blocktankRepo)
        val before = sut.sendUiState.value
        val reset = async { sut.resetSendState() }
        runCurrent()
        assertTrue(entered.isCompleted)

        reset.cancelAndJoin()
        release.complete(Unit)
        advanceUntilIdle()

        assertTrue(reset.isCancelled)
        assertEquals(before, sut.sendUiState.value)
        verify(blocktankRepo, never()).refreshInfo()
    }

    @Test
    fun `replacing a sheet cancels its pending admission`() = test {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var cancelled = false
        sut.showSheet(Sheet.Send()) {
            entered.complete(Unit)
            try {
                release.await()
                true
            } finally {
                cancelled = true
            }
        }
        runCurrent()
        assertTrue(entered.isCompleted)
        assertNull(sut.currentSheet.value)

        sut.showScannerSheet()
        release.complete(Unit)
        advanceUntilIdle()

        assertTrue(cancelled)
        assertTrue(sut.currentSheet.value is Sheet.QrScanner)
    }

    @Test
    fun `required wallet recovery rejects a payment deeplink before fee lookup`() = test {
        sut.setIsAuthenticated(true)
        whenever(keychain.exists(Keychain.Key.PAYKIT_PENDING_BACKUP_RESTORE.name)).thenReturn(true)
        val input = "bitcoin:$REGTEST_ADDRESS?amount=0.0001"
        whenever(coreService.decode(input)).thenReturn(
            Scanner.OnChain(OnChainInvoice(REGTEST_ADDRESS, 10_000u, null, null, null)),
        )
        clearInvocations(blocktankRepo)

        sut.handleDeeplinkIntent(Intent(Intent.ACTION_VIEW, input.toUri()))
        advanceUntilIdle()

        verify(blocktankRepo, never()).refreshInfo()
        assertNull(sut.currentSheet.value)
    }

    @Test
    fun `required USDT recovery rejects a payment deeplink before fee lookup`() = test {
        sut.setIsAuthenticated(true)
        whenever(keychain.exists(Keychain.Key.USDT_PENDING_BACKUP_RESTORE.name)).thenReturn(true)
        val input = "bitcoin:$REGTEST_ADDRESS?amount=0.0001"
        whenever(coreService.decode(input)).thenReturn(
            Scanner.OnChain(OnChainInvoice(REGTEST_ADDRESS, 10_000u, null, null, null)),
        )
        clearInvocations(blocktankRepo)

        sut.handleDeeplinkIntent(Intent(Intent.ACTION_VIEW, input.toUri()))
        advanceUntilIdle()

        verify(blocktankRepo, never()).refreshInfo()
        assertNull(sut.currentSheet.value)
    }

    @Test
    fun `unreadable required recovery rejects send initialization before fee lookup`() = test {
        whenever(keychain.exists(Keychain.Key.PAYKIT_PENDING_BACKUP_RESTORE.name))
            .thenAnswer { throw AppError("Keychain unavailable") }
        clearInvocations(blocktankRepo)
        val before = sut.sendUiState.value

        sut.resetSendState()
        advanceUntilIdle()

        verify(blocktankRepo, never()).refreshInfo()
        assertEquals(before, sut.sendUiState.value)
    }

    @Test
    fun `recovery beginning during a delayed deeplink blocks its fee lookup`() = test {
        sut.setIsAuthenticated(true)
        val input = "bitcoin:$REGTEST_ADDRESS?amount=0.0001"
        sut.handleDeeplinkIntent(Intent(Intent.ACTION_VIEW, input.toUri()))
        runCurrent()
        whenever(keychain.exists(Keychain.Key.USDT_PENDING_BACKUP_RESTORE.name)).thenReturn(true)
        clearInvocations(blocktankRepo)

        advanceUntilIdle()

        verify(blocktankRepo, never()).refreshInfo()
        assertNull(sut.currentSheet.value)
    }

    @Test
    fun `unlock does not replay a payment queued for a replaced wallet`() = test {
        sut.setIsAuthenticated(false)
        val input = "bitcoin:$REGTEST_ADDRESS?amount=0.0001"
        sut.handleDeeplinkIntent(Intent(Intent.ACTION_VIEW, input.toUri()))
        runCurrent()
        walletGeneration++
        clearInvocations(blocktankRepo)

        sut.setIsAuthenticated(true)
        advanceUntilIdle()

        verify(blocktankRepo, never()).refreshInfo()
        assertNull(sut.currentSheet.value)
    }

    @Test
    fun `payment received during recovery is discarded but a new request after recovery is allowed`() = test {
        whenever(coreService.validateBitcoinAddress(REGTEST_ADDRESS)).thenReturn(
            ValidationResult(REGTEST_ADDRESS, NetworkType.REGTEST, AddressType.P2WPKH),
        )
        balanceState.value = BalanceState(maxSendOnchainSats = 100_000u)
        sut.setIsAuthenticated(false)
        val input = "bitcoin:$REGTEST_ADDRESS?amount=0.0001"
        whenever(coreService.decode(input)).thenReturn(
            Scanner.OnChain(OnChainInvoice(REGTEST_ADDRESS, 10_000u, null, null, null)),
        )
        whenever(keychain.exists(Keychain.Key.PAYKIT_PENDING_BACKUP_RESTORE.name)).thenReturn(true)
        sut.handleDeeplinkIntent(Intent(Intent.ACTION_VIEW, input.toUri()))
        runCurrent()
        whenever(keychain.exists(Keychain.Key.PAYKIT_PENDING_BACKUP_RESTORE.name)).thenReturn(false)
        clearInvocations(blocktankRepo)

        sut.setIsAuthenticated(true)
        advanceUntilIdle()
        verify(blocktankRepo, never()).refreshInfo()
        assertNull(sut.currentSheet.value)

        sut.handleDeeplinkIntent(Intent(Intent.ACTION_VIEW, input.toUri()))
        advanceUntilIdle()
        verify(blocktankRepo).refreshInfo()
        assertTrue(sut.currentSheet.value is Sheet.Send)
    }

    @Test
    fun `recovery beginning during settings load stops send initialization before fees`() = test {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        whenever(settingsStore.data).thenReturn(
            flow {
                entered.complete(Unit)
                release.await()
                emit(SettingsData())
            }
        )
        val before = sut.sendUiState.value
        clearInvocations(blocktankRepo)
        val reset = async { sut.resetSendState() }
        entered.await()
        whenever(keychain.exists(Keychain.Key.USDT_PENDING_BACKUP_RESTORE.name)).thenReturn(true)
        release.complete(Unit)

        assertFalse(reset.await())
        verify(blocktankRepo, never()).refreshInfo()
        assertEquals(before, sut.sendUiState.value)
    }

    @Test
    fun `fee completion from an ended wallet cannot replace current send state`() = test {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        whenever(blocktankRepo.refreshInfo()).doSuspendableAnswer {
            entered.complete(Unit)
            release.await()
            Result.success(Unit)
        }
        val before = sut.sendUiState.value
        val reset = async { sut.resetSendState() }
        entered.await()
        walletGeneration++
        release.complete(Unit)

        assertFalse(reset.await())
        assertEquals(before, sut.sendUiState.value)
    }

    @Test
    fun `recovery mode deeplink enables recovery mode`() = test {
        sut.handleDeeplinkIntent(recoveryModeIntent())
        advanceUntilIdle()

        verify(lightningRepo).setRecoveryMode(true)
    }

    @Test
    fun `deeplink from NFC tag tap is processed`() = test {
        sut.handleDeeplinkIntent(recoveryModeIntent(action = NfcAdapter.ACTION_NDEF_DISCOVERED))
        advanceUntilIdle()

        verify(lightningRepo).setRecoveryMode(true)
    }

    @Test
    fun `intent without deeplink action is ignored`() = test {
        sut.handleDeeplinkIntent(recoveryModeIntent(action = Intent.ACTION_MAIN))
        advanceUntilIdle()

        verify(lightningRepo, never()).setRecoveryMode(any())
    }

    @Test
    fun `connectBTCPay hides sheet and shows success toast`() = test {
        val setup = samRockSetupRequest()
        whenever(samRockRepo.registerBitcoinOnchain(setup)).thenReturn(Result.success(Unit))
        sut.showSheet(Sheet.BTCPayConnection(setup))
        advanceUntilIdle()

        sut.connectBTCPay(setup)
        advanceUntilIdle()

        assertNull(sut.currentSheet.value)
        verify(toastManager).enqueue(
            check {
                assertEquals("BTCPayConnectedToast", it.testTag)
            }
        )
    }

    @Test
    fun `connectBTCPay failure keeps sheet and shows error toast`() = test {
        val setup = samRockSetupRequest()
        whenever(samRockRepo.registerBitcoinOnchain(setup)).thenReturn(Result.failure(AppError("failed")))
        sut.showSheet(Sheet.BTCPayConnection(setup))
        advanceUntilIdle()

        sut.connectBTCPay(setup)
        advanceUntilIdle()

        val sheet = sut.currentSheet.value
        assertTrue(sheet is Sheet.BTCPayConnection)
        assertFalse(sheet.isConnecting)
        assertEquals("failed", sheet.errorText)
        verify(toastManager).enqueue(
            check {
                assertEquals("BTCPayConnectionErrorToast", it.testTag)
            }
        )
    }

    @Test
    fun `clipboard HTTP wrappers with interior terminators do not invoke core before confirmation`() = test {
        val lnurl = "lnurl1dp68gurn8ghj7mrww4exctnrdakj7"
        for (terminator in listOf("\r", "\u0085", "\u2028", "\u2029")) {
            for (prefix in listOf("", "bitkit://", "lightning:bitkit://")) {
                assertTrue(sut.canDecodeClipboard("${prefix}https://example.com/$terminator?lightning=$lnurl"))
            }
        }
        verify(coreService, never()).decode(any())
    }

    @Test
    fun `clipboard normalization variants do not invoke core before confirmation`() = test {
        val lnurl = "lnurl1dp68gurn8ghj7mrww4exctnrdakj7"
        for (input in listOf(
            "\u0085$lnurl",
            "bitkit://lightning: $lnurl",
            "bitkit://bitkbitkit://it://$lnurl",
            "bitkit://lightning: alice@example.com",
        )) {
            assertTrue(sut.canDecodeClipboard(input), input)
        }
        verify(coreService, never()).decode(any())
    }

    @Test
    fun `refused bip21 inputs show decoding errors while other scans keep generic warning`() = test {
        val first = "bitcoin:$REGTEST_ADDRESS?amount=0.000035&message=Bitkit"
        val doubled = first + "bitcoin:$REGTEST_ADDRESS?amount=0.00005&message=Bitkit"
        for (input in listOf(doubled, "BITCOIN:$REGTEST_ADDRESS?amount=1&AMOUNT=2", "ordinary unsupported text")) {
            whenever(coreService.decode(input)).doSuspendableAnswer { throw AppError("Invalid payment URI") }
            whenever(context.getString(R.string.other__scan_err_decoding)).thenReturn("Decoding Error")
            whenever(context.getString(R.string.other__qr_error_header)).thenReturn("Unable To Read QR")
            sut.setIsAuthenticated(true)
            clearInvocations(toastManager)
            sut.onScanResult(input)
            advanceUntilIdle()
            val captor = argumentCaptor<Toast>()
            verify(toastManager, atLeastOnce()).enqueue(captor.capture())
            val expected = if (input.startsWith("bitcoin:", ignoreCase = true)) {
                Triple(Toast.ToastType.ERROR, "Decoding Error", "InvalidAddressToast")
            } else {
                Triple(Toast.ToastType.WARNING, "Unable To Read QR", null)
            }
            assertEquals(expected, Triple(captor.lastValue.type, captor.lastValue.title, captor.lastValue.testTag))
        }
    }

    @Test
    fun `a code that cannot be paid closes the send sheet`() = test {
        val expired = lightningInvoice("lnbcrt1expired", 500u).copy(isExpired = true)
        whenever { coreService.decode("lnbcrt1expired") }.thenReturn(Scanner.Lightning(expired))
        whenever { coreService.decode("unsupported") }.doSuspendableAnswer { throw AppError("Unsupported") }
        sut.setIsAuthenticated(true)
        for (input in listOf("lnbcrt1expired", "unsupported")) {
            sut.showSheet(Sheet.Send(SendRoute.Recipient))
            runCurrent()

            sut.onScanResult(input)
            advanceUntilIdle()

            assertNull(sut.currentSheet.value, input)
        }
    }

    @Test
    fun `clipboard network candidates do not invoke core before confirmation`() = test {
        for (input in listOf(
            "lnurl1dp68gurn8ghj7mrww4exctnrdakj7",
            "LNURL1DP68GURN8GHJ7MRWW4EXCTNRDAKJ7",
            "lightning:lnurl1dp68gurn8ghj7mrww4exctnrdakj7",
            "alice@example.com",
            "bitkit://lightning:alice@example.com",
            "lightning:bitkit://alice@example.com",
            "bitkit:// alice@example.com",
            "https://example.com/pay?lightning=lnurl1dp68gurn8ghj7mrww4exctnrdakj7",
        )) {
            assertTrue(sut.canDecodeClipboard(input), input)
        }
        verify(coreService, never()).decode(any())
        sut.mainScreenEffect.test {
            sut.onClipboardAutoRead("alice@example.com")
            assertEquals(MainScreenEffect.ProcessClipboardAutoRead("alice@example.com"), awaitItem())
        }
    }

    @Test
    fun `clipboard bip21 with LNURL metadata still uses local core validation`() = test {
        val uri = "bitcoin:$REGTEST_ADDRESS?amount=0.000035&lightning=lnurl1dp68gurn8ghj7mrww4exctnrdakj7"
        whenever(coreService.decode(uri)).thenReturn(mock())
        assertTrue(sut.canDecodeClipboard(uri))
        verify(coreService).decode(uri)
        val malformed = "$uri&AMOUNT=0.00005"
        whenever(coreService.decode(malformed)).doSuspendableAnswer { throw AppError("Invalid payment URI") }
        assertFalse(sut.canDecodeClipboard(malformed))
        verify(coreService).decode(malformed)
    }

    @Test
    fun `canDecodeClipboard accepts SamRock setup without core decode`() = test {
        val setupUrl = "https://btcpay.example.com/plugins/store/samrock/protocol?setup=btc-chain&otp=secret"
        clearInvocations(coreService)

        assertTrue(sut.canDecodeClipboard(setupUrl))
        verify(coreService, never()).decode(any())
    }

    @Test
    fun `canDecodeClipboard accepts invalid SamRock setup without core decode`() = test {
        val setupUrl = "http://btcpay.example.com/plugins/store/samrock/protocol?setup=btc-chain&otp=secret"
        clearInvocations(coreService)

        assertTrue(sut.canDecodeClipboard(setupUrl))
        verify(coreService, never()).decode(any())
    }

    @Test
    fun `paste SamRock setup opens BTCPay connection sheet without core decode`() = test {
        val clipData = mock<ClipData>()
        val item = mock<ClipData.Item>()
        whenever(item.text).thenReturn(SAMROCK_SETUP_URL)
        whenever(clipData.getItemAt(0)).thenReturn(item)
        whenever(clipboardManager.primaryClip).thenReturn(clipData)
        clearInvocations(coreService)

        sut.setSendEvent(SendEvent.Paste)
        advanceUntilIdle()

        val sheet = sut.currentSheet.value
        assertTrue(sheet is Sheet.BTCPayConnection)
        assertEquals("secret", sheet.setup.otp)
        verify(coreService, never()).decode(any())
    }

    @Test
    fun `paste empty clipboard shows warning without core decode`() = test {
        whenever(clipboardManager.primaryClip).thenReturn(null)
        clearInvocations(coreService)

        sut.setSendEvent(SendEvent.Paste)
        advanceUntilIdle()

        assertNull(sut.currentSheet.value)
        verify(toastManager).enqueue(any())
        verify(coreService, never()).decode(any())
    }

    @Test
    fun `scanner sheet SamRock result opens BTCPay connection sheet without core decode`() = test {
        clearInvocations(coreService)

        sut.showScannerSheet()
        advanceUntilIdle()
        assertTrue(sut.currentSheet.value is Sheet.QrScanner)

        sut.onScannerSheetResult(SAMROCK_SETUP_URL)
        advanceUntilIdle()

        val sheet = sut.currentSheet.value
        assertTrue(sheet is Sheet.BTCPayConnection)
        assertEquals("secret", sheet.setup.otp)
        verify(coreService, never()).decode(any())
    }

    @Test
    fun `scanner sheet handler is bypassed for SamRock result`() = test {
        var handled = false
        clearInvocations(coreService)

        sut.showScannerSheet {
            handled = true
        }
        advanceUntilIdle()
        assertTrue(sut.currentSheet.value is Sheet.QrScanner)

        sut.onScannerSheetResult(SAMROCK_SETUP_URL)
        advanceUntilIdle()

        val sheet = sut.currentSheet.value
        assertTrue(sheet is Sheet.BTCPayConnection)
        assertFalse(handled)
        verify(coreService, never()).decode(any())
    }

    @Test
    fun `scanner sheet shows back button by default`() = test {
        sut.showScannerSheet()
        advanceUntilIdle()

        assertEquals(Sheet.QrScanner(showBackButton = true, readsNearby = true), sut.currentSheet.value)

        sut.hideScannerSheet()
        advanceUntilIdle()

        assertNull(sut.currentSheet.value)
    }

    @Test
    fun `scanner sheet opened for a setting does not read nearby payments`() = test {
        sut.showScannerSheet { }
        advanceUntilIdle()
        assertEquals(Sheet.QrScanner(readsNearby = false), sut.currentSheet.value)

        sut.showScannerSheet(isPubkyScan = true) { }
        advanceUntilIdle()
        assertEquals(Sheet.QrScanner(isPubkyScan = true, readsNearby = false), sut.currentSheet.value)
    }

    @Test
    fun `scanner sheet can hide back button for tab bar entry`() = test {
        sut.showScannerSheet(showBackButton = false)
        advanceUntilIdle()

        assertEquals(Sheet.QrScanner(showBackButton = false, readsNearby = true), sut.currentSheet.value)
    }

    @Test
    fun `canSwitchWallet is false when amount equals dust limit`() = test {
        balanceState.value = BalanceState(
            maxSendOnchainSats = 100_000u,
            maxSendLightningSats = 100_000u,
        )
        setUnifiedState(amount = 546u)
        advanceUntilIdle()

        assertFalse(sut.sendUiState.value.canSwitchWallet)
    }

    @Test
    fun `canSwitchWallet is true when amount above dust limit and within both balances`() = test {
        balanceState.value = BalanceState(
            maxSendOnchainSats = 100_000u,
            maxSendLightningSats = 100_000u,
        )
        setUnifiedState(amount = 1000u)
        advanceUntilIdle()

        assertTrue(sut.sendUiState.value.canSwitchWallet)
    }

    @Test
    fun `canSwitchWallet is false when amount exceeds onchain balance`() = test {
        balanceState.value = BalanceState(
            maxSendOnchainSats = 500u,
            maxSendLightningSats = 100_000u,
        )
        setUnifiedState(amount = 1000u)
        advanceUntilIdle()

        assertFalse(sut.sendUiState.value.canSwitchWallet)
    }

    @Test
    fun `USDT URI scans preserve the amount and bypass Bitcoin decoding`() = test {
        val recipient = "0x18503bD685aF84E6A7bC289898bAa1C3f5d8527E"
        val uri = "ethereum:0xfd086bc7cd5c481dcc9c85ebe478a1c0b69fcbb9@42161/transfer?address=$recipient"
        Mockito.mockStatic(Class.forName("to.bitkit.repositories.UsdtRepoKt")).use { parser ->
            val cases = listOf(Triple("", null, ""), Triple("&uint256=10001", 10001uL, "0.010001"))
            for ((suffix, amount, display) in cases) {
                parser.`when`<Result<UsdtPaymentRequest>> {
                    parseUsdtPaymentRequest(uri + suffix, UsdtDestination.ARBITRUM)
                }
                    .thenReturn(Result.success(UsdtPaymentRequest(recipient, amount, 42161u)))
                sut.mainScreenEffect.test {
                    sut.onScanResult(uri + suffix)
                    advanceUntilIdle()
                    if (Env.isUsdtEnabled) {
                        assertEquals(MainScreenEffect.Navigate(Routes.UsdtPayment(recipient, display)), awaitItem())
                    }
                    expectNoEvents()
                }
            }
        }
        verify(coreService, never()).decode(any())
        verify(usdtRepo, never()).quote(any(), any(), any(), any())
    }

    @Test
    fun `manual USDT URI validation preserves routing and hardware restrictions`() = test {
        val recipient = "0x18503bD685aF84E6A7bC289898bAa1C3f5d8527E"
        val uri = "ethereum:0xfd086bc7cd5c481dcc9c85ebe478a1c0b69fcbb9@42161/transfer?address=$recipient&uint256=10001"
        Mockito.mockStatic(Class.forName("to.bitkit.repositories.UsdtRepoKt")).use { parser ->
            parser.`when`<Result<UsdtPaymentRequest>> { parseUsdtPaymentRequest(uri, UsdtDestination.ARBITRUM) }
                .thenReturn(Result.success(UsdtPaymentRequest(recipient, 10001u, 42161u)))
            sut.showSheet(Sheet.Send())
            sut.setSendEvent(SendEvent.AddressChange(uri))
            advanceUntilIdle()
            assertEquals(Env.isUsdtEnabled, sut.sendUiState.value.isAddressInputValid)
            sut.mainScreenEffect.test {
                sut.setSendEvent(SendEvent.AddressContinue(uri))
                advanceUntilIdle()
                if (Env.isUsdtEnabled) {
                    assertEquals(MainScreenEffect.Navigate(Routes.UsdtPayment(recipient, "0.010001")), awaitItem())
                }
                expectNoEvents()
            }
            sut.showSheet(Sheet.Send(hardwareWalletId = HARDWARE_WALLET_ID))
            sut.setSendEvent(SendEvent.AddressChange(uri))
            advanceUntilIdle()
            assertFalse(sut.sendUiState.value.isAddressInputValid)

            sut.showSheet(Sheet.Send())
            parser.`when`<Result<UsdtPaymentRequest>> { parseUsdtPaymentRequest(uri, UsdtDestination.ARBITRUM) }
                .thenReturn(Result.failure(UsdtException.WrongNetwork()))
            sut.setSendEvent(SendEvent.AddressChange(uri))
            advanceUntilIdle()
            assertFalse(sut.sendUiState.value.isAddressInputValid)
        }
        verify(coreService, never()).decode(any())
    }

    @Test
    fun `manual invoice Spark cannot cover waits for the node before checking capacity`() = test {
        val bolt11 = "lnbcrt1manualwait"
        stubLightningScan(bolt11 = bolt11, amountSats = 50_000u)
        whenever(lightningRepo.canSendWithSpark(50_000u)).thenReturn(false)
        whenever(lightningRepo.getLastKnownNodeId()).thenReturn(OWN_NODE_ID)
        sut.showSheet(Sheet.Send())

        sut.setSendEvent(SendEvent.AddressChange(bolt11))
        advanceUntilIdle()

        inOrder(lightningRepo) {
            verify(lightningRepo).awaitPendingNodeStart()
            verify(lightningRepo).waitForUsableChannels(awaitUsable = true)
            verify(lightningRepo).canSend(50_000u)
        }
        assertTrue(sut.sendUiState.value.isAddressInputValid)
    }

    @Test
    fun `manual invoice waits for a running node's channels to reconnect`() = test {
        val bolt11 = "lnbcrt1manualreconnect"
        stubLightningScan(bolt11 = bolt11, amountSats = 50_000u)
        whenever(lightningRepo.canSendWithSpark(50_000u)).thenReturn(false)
        whenever(lightningRepo.getLastKnownNodeId()).thenReturn(OWN_NODE_ID)
        val reconnecting = createChannelDetails().copy(channelId = "reconnecting", isUsable = false)
        whenever(lightningRepo.lightningState).thenReturn(
            MutableStateFlow(
                LightningState(
                    nodeLifecycleState = NodeLifecycleState.Running,
                    channels = persistentListOf(reconnecting),
                )
            )
        )
        sut.showSheet(Sheet.Send())

        sut.setSendEvent(SendEvent.AddressChange(bolt11))
        advanceUntilIdle()

        inOrder(lightningRepo) {
            verify(lightningRepo).waitForUsableChannels(awaitUsable = true)
            verify(lightningRepo).canSend(50_000u)
        }
    }

    @Test
    fun `manual invoice with usable channels refreshes node state once`() = test {
        val bolt11 = "lnbcrt1manualusable"
        stubLightningScan(bolt11 = bolt11, amountSats = 50_000u)
        whenever(lightningRepo.canSendWithSpark(50_000u)).thenReturn(false)
        whenever(lightningRepo.getLastKnownNodeId()).thenReturn(OWN_NODE_ID)
        val usable = createChannelDetails().copy(channelId = "usable", isUsable = true)
        whenever(lightningRepo.lightningState).thenReturn(
            MutableStateFlow(
                LightningState(nodeLifecycleState = NodeLifecycleState.Running, channels = persistentListOf(usable))
            )
        )
        sut.showSheet(Sheet.Send())

        sut.setSendEvent(SendEvent.AddressChange(bolt11))
        advanceUntilIdle()

        verify(lightningRepo, times(1)).syncState()
        verify(lightningRepo, never()).waitForUsableChannels(any())
        verify(lightningRepo).canSend(50_000u)
    }

    @Test
    fun `manual invoice refreshes channels a dropped peer left marked usable`() = test {
        val bolt11 = "lnbcrt1manualstale"
        stubLightningScan(bolt11 = bolt11, amountSats = 50_000u)
        whenever(lightningRepo.canSendWithSpark(50_000u)).thenReturn(false)
        whenever(lightningRepo.getLastKnownNodeId()).thenReturn(OWN_NODE_ID)
        val usable = createChannelDetails().copy(channelId = "dropped", isUsable = true)
        val state = MutableStateFlow(
            LightningState(nodeLifecycleState = NodeLifecycleState.Running, channels = persistentListOf(usable))
        )
        whenever(lightningRepo.lightningState).thenReturn(state)
        doAnswer {
            state.value = state.value.copy(channels = persistentListOf(usable.copy(isUsable = false)))
            null
        }.whenever(lightningRepo).syncState()
        sut.showSheet(Sheet.Send())

        sut.setSendEvent(SendEvent.AddressChange(bolt11))
        advanceUntilIdle()

        inOrder(lightningRepo) {
            verify(lightningRepo).syncState()
            verify(lightningRepo).waitForUsableChannels(awaitUsable = true)
            verify(lightningRepo).canSend(50_000u)
        }
    }

    @Test
    fun `scanned invoice Spark cannot cover waits for a pending node start before checking capacity`() = test {
        val bolt11 = "lnbcrt1scanwait"
        stubLightningScan(bolt11 = bolt11, amountSats = 50_000u)
        whenever(lightningRepo.canSendWithSpark(50_000u)).thenReturn(false)
        whenever(lightningRepo.getLastKnownNodeId()).thenReturn(OWN_NODE_ID)

        sut.onScanResult(bolt11)
        advanceUntilIdle()

        inOrder(lightningRepo) {
            verify(lightningRepo).awaitPendingNodeStart()
            verify(lightningRepo).waitForUsableChannels(awaitUsable = true)
            verify(lightningRepo).canSend(50_000u)
        }
    }

    @Test
    fun `a home-scanner invoice waiting for the node shows a wait toast until the wait ends`() = test {
        val bolt11 = "lnbcrt1scantoast"
        stubLightningScan(bolt11 = bolt11, amountSats = 50_000u)
        whenever(lightningRepo.canSendWithSpark(50_000u)).thenReturn(false)
        whenever(lightningRepo.getLastKnownNodeId()).thenReturn(OWN_NODE_ID)
        val nodeStarted = CompletableDeferred<Unit>()
        whenever(lightningRepo.awaitPendingNodeStart()).doSuspendableAnswer { nodeStarted.await() }
        whenever(context.getString(R.string.lightning__sync_connecting))
            .thenReturn("<accent>Connecting</accent>\nto network")
        sut.setIsAuthenticated(true)
        runCurrent()
        clearInvocations(toastManager)

        sut.onScanResult(bolt11)
        advanceTimeBy(2.seconds.inWholeMilliseconds)
        verify(toastManager).enqueue(
            check {
                assertEquals(AppViewModel.NODE_WAIT_TOAST_TAG, it.testTag)
                assertEquals("Connecting to network", it.title)
            }
        )

        nodeStarted.complete(Unit)
        advanceUntilIdle()
        // Dismissed before the scan goes on to a result toast, which would otherwise re-queue it
        inOrder(toastManager, lightningRepo) {
            verify(toastManager).dismiss(check { assertEquals(AppViewModel.NODE_WAIT_TOAST_TAG, it.testTag) })
            verify(lightningRepo).canSend(50_000u)
        }
    }

    @Test
    fun `manual invoice Spark covers skips the queued node start`() = test {
        val bolt11 = "lnbcrt1manualspark"
        stubLightningScan(bolt11 = bolt11, amountSats = 5_000u)
        whenever(lightningRepo.canSendWithSpark(5_000u)).thenReturn(true)
        whenever(lightningRepo.getLastKnownNodeId()).thenReturn(OWN_NODE_ID)
        sut.showSheet(Sheet.Send())

        sut.setSendEvent(SendEvent.AddressChange(bolt11))
        advanceUntilIdle()

        verify(lightningRepo, never()).awaitPendingNodeStart()
        verify(lightningRepo, never()).waitForUsableChannels(awaitUsable = true)
    }

    @Test
    fun `a manual invoice Spark covers waits for the node's first run after launch`() = test {
        val bolt11 = "lnbcrt1manualfirstrun"
        val nodeStarted = stubStartingNode(bolt11)
        whenever(lightningRepo.canSend(any())).thenReturn(true)
        whenever(lightningRepo.canSendWithSpark(any())).thenReturn(true)
        sut.showSheet(Sheet.Send())

        sut.setSendEvent(SendEvent.AddressChange(bolt11))
        advanceTimeBy(10.seconds)
        assertTrue(sut.isSendWaitingForNode.value)
        assertFalse(sut.sendUiState.value.isAddressInputValid)

        nodeStarted.complete(Unit)
        advanceUntilIdle()
        assertFalse(sut.isSendWaitingForNode.value)
        assertTrue(sut.sendUiState.value.isAddressInputValid)
        verify(lightningRepo).waitForUsableChannels(awaitUsable = false)
    }

    @Test
    fun `a manual own spark invoice is refused once spark connects during the wait`() = test {
        val bolt11 = "lnbcrt1manualownspark"
        stubStartingNode(bolt11)
        whenever(lightningRepo.canSend(any())).thenAnswer { isSparkAloneReady.value }
        // Its Spark address tells it, which only a connected Spark can read.
        whenever(lightningRepo.isOwnSparkInvoice(bolt11, "010203")).thenAnswer { isSparkAloneReady.value }
        val told = toldByToasts()
        sut.showSheet(Sheet.Send())

        sut.setSendEvent(SendEvent.AddressChange(bolt11))
        advanceTimeBy(10.seconds)
        assertTrue(sut.isSendWaitingForNode.value)
        isSparkAloneReady.value = true
        advanceTimeBy(1.seconds)

        assertFalse(sut.isSendWaitingForNode.value)
        assertEquals(listOf("SelfPaymentToast"), told)
        assertFalse(sut.sendUiState.value.isAddressInputValid)
    }

    @Test
    fun `manual invoice with the node running checks capacity without waiting`() = test {
        val bolt11 = "lnbcrt1manualrunning"
        stubLightningScan(bolt11 = bolt11, amountSats = 50_000u)
        whenever(lightningRepo.canSendWithSpark(50_000u)).thenReturn(false)
        whenever(lightningRepo.getLastKnownNodeId()).thenReturn(OWN_NODE_ID)
        whenever(lightningRepo.lightningState)
            .thenReturn(MutableStateFlow(LightningState(nodeLifecycleState = NodeLifecycleState.Running)))
        sut.showSheet(Sheet.Send())

        sut.setSendEvent(SendEvent.AddressChange(bolt11))
        advanceUntilIdle()

        verify(lightningRepo, never()).waitForUsableChannels(any())
        verify(lightningRepo).canSend(50_000u)
    }

    @Test
    fun `closing Send cancels a typed invoice's node wait`() = test {
        val bolt11 = "lnbcrt1manualclosed"
        stubLightningScan(bolt11 = bolt11, amountSats = 50_000u)
        whenever(lightningRepo.canSendWithSpark(50_000u)).thenReturn(false)
        whenever(lightningRepo.getLastKnownNodeId()).thenReturn(OWN_NODE_ID)
        val nodeReady = CompletableDeferred<Unit>()
        whenever(lightningRepo.waitForUsableChannels(any())).doSuspendableAnswer { nodeReady.await() }
        sut.showSheet(Sheet.Send())
        sut.setSendEvent(SendEvent.AddressChange(bolt11))
        advanceTimeBy(5_000)
        runCurrent()
        assertTrue(sut.isSendWaitingForNode.value)

        sut.hideSheet()
        runCurrent()
        nodeReady.complete(Unit)
        advanceUntilIdle()

        assertFalse(sut.isSendWaitingForNode.value)
        assertFalse(sut.sendUiState.value.isAddressInputValid)
    }

    @Test
    fun `amount Spark can pay keeps the routing fee reserve`() = test {
        balanceState.value = BalanceState(maxSendLightningSats = 10_000u)
        whenever(lightningRepo.canSendWithSpark(9_950u)).thenReturn(true)
        whenever(lightningRepo.canSendWithSpark(10_000u)).thenReturn(true)
        whenever(lightningRepo.canSendWithSpark(10_050u)).thenReturn(false)
        whenever(lightningRepo.canSend(any())).thenReturn(true)
        setSendState(SendUiState(payMethod = SendMethod.LIGHTNING, estimatedRoutingFee = 100u))

        sut.setSendEvent(SendEvent.AmountChange(9_950u))
        advanceUntilIdle()
        assertFalse(sut.sendUiState.value.isAmountInputValid)

        sut.setSendEvent(SendEvent.AmountChange(9_900u))
        advanceUntilIdle()
        assertTrue(sut.sendUiState.value.isAmountInputValid)
    }

    @Test
    fun `amount over Spark's reserve is refused while a running node's channels reconnect`() = test {
        balanceState.value = BalanceState(maxSendLightningSats = 100_000u)
        val reconnecting = createChannelDetails().copy(channelId = "reconnecting", isUsable = false)
        whenever(lightningRepo.lightningState).thenReturn(
            MutableStateFlow(
                LightningState(
                    nodeLifecycleState = NodeLifecycleState.Running,
                    channels = persistentListOf(reconnecting),
                )
            )
        )
        whenever(lightningRepo.canSendWithSpark(1u)).thenReturn(true)
        whenever(lightningRepo.canSendWithSpark(40_000u)).thenReturn(true)
        whenever(lightningRepo.canSendWithSpark(40_050u)).thenReturn(false)
        whenever(lightningRepo.canSend(any())).thenReturn(true)
        setSendState(
            SendUiState(
                payMethod = SendMethod.LIGHTNING,
                decodedInvoice = lightningInvoice(bolt11 = "lnbcrt1amountless", amountSats = 0u),
                estimatedRoutingFee = 100u,
            )
        )

        sut.setSendEvent(SendEvent.AmountChange(39_950u))
        advanceUntilIdle()
        assertFalse(sut.sendUiState.value.isAmountInputValid)

        sut.setSendEvent(SendEvent.AmountChange(39_900u))
        advanceUntilIdle()
        assertTrue(sut.sendUiState.value.isAmountInputValid)
    }

    @Test
    fun `max quote uses the displayed Spark limit and revalidates the entered amount`() = test {
        val bolt11 = "lnbcrt1maxspark"
        balanceState.value = BalanceState(maxSendLightningSats = 100_000u)
        whenever(lightningRepo.canSendWithSpark(1u)).thenReturn(true)
        whenever(lightningRepo.canSendWithSpark(40_000u)).thenReturn(true)
        val quote = CompletableDeferred<Result<ULong>>()
        whenever(lightningRepo.estimateMaxSendFee(bolt11, 40_000u)).doSuspendableAnswer { quote.await() }
        setSendState(SendUiState(payMethod = SendMethod.LIGHTNING, decodedInvoice = lightningInvoice(bolt11, 0u)))

        sut.setSendEvent(SendEvent.AmountMax(40_000u))
        advanceUntilIdle()
        assertTrue(sut.sendUiState.value.isAmountInputValid)

        sut.setSendEvent(SendEvent.EstimateMaxRoutingFee(bolt11, 40_000u))
        runCurrent()
        assertTrue(sut.sendUiState.value.awaitsSparkMaxFee)
        sut.sendEffect.test {
            sut.setSendEvent(SendEvent.AmountContinue)
            advanceUntilIdle()
            expectNoEvents()
        }
        quote.complete(Result.success(120u))
        advanceUntilIdle()
        assertFalse(sut.sendUiState.value.awaitsSparkMaxFee)

        assertEquals(120uL, sut.sendUiState.value.estimatedRoutingFee)
        assertFalse(sut.sendUiState.value.isAmountInputValid)
        sut.sendEffect.test {
            sut.setSendEvent(SendEvent.AmountContinue)
            advanceUntilIdle()
            expectNoEvents()
        }
    }

    @Test
    fun `a max quote after continue accepted the amount waits until amount shows again`() = test {
        val bolt11 = "lnbcrt1maxaccepted"
        whenever(lightningRepo.lightningState)
            .thenReturn(MutableStateFlow(LightningState(nodeLifecycleState = NodeLifecycleState.Running)))
        balanceState.value = BalanceState(maxSendLightningSats = 195_000u)
        whenever(lightningRepo.canSendWithSpark(any())).thenReturn(false)
        whenever(lightningRepo.canSend(any())).thenReturn(true)
        whenever(lightningRepo.estimateMaxSendFee(bolt11, 195_000u)).thenReturn(Result.success(2u))
        setSendState(SendUiState(payMethod = SendMethod.LIGHTNING, decodedInvoice = lightningInvoice(bolt11, 0u)))
        sut.setSendEvent(SendEvent.AmountChange(194_999u))
        advanceUntilIdle()

        sut.sendEffect.test {
            sut.setSendEvent(SendEvent.AmountContinue)
            advanceUntilIdle()
            assertEquals(SendEffect.NavigateToConfirm, awaitItem())
        }
        sut.setSendEvent(SendEvent.EstimateMaxRoutingFee(bolt11, 195_000u))
        advanceUntilIdle()
        assertTrue(sut.sendUiState.value.isAmountInputValid)

        // Back to Amount: it is asked for a new quote even with unchanged keys, and that quote applies
        val request = sut.sendUiState.value.maxQuoteRequest
        sut.onAmountShown()
        assertEquals(request + 1, sut.sendUiState.value.maxQuoteRequest)
        sut.setSendEvent(SendEvent.EstimateMaxRoutingFee(bolt11, 195_000u))
        advanceUntilIdle()
        assertEquals(2uL, sut.sendUiState.value.estimatedRoutingFee)
        assertFalse(sut.sendUiState.value.isAmountInputValid)
    }

    @Test
    fun `max quote holds Continue with the node running too`() = test {
        val bolt11 = "lnbcrt1maxrunning"
        whenever(lightningRepo.lightningState)
            .thenReturn(MutableStateFlow(LightningState(nodeLifecycleState = NodeLifecycleState.Running)))
        balanceState.value = BalanceState(maxSendLightningSats = 40_000u)
        whenever(lightningRepo.canSendWithSpark(any())).thenReturn(true)
        whenever(lightningRepo.canSend(any())).thenReturn(true)
        val quote = CompletableDeferred<Result<ULong>>()
        whenever(lightningRepo.estimateMaxSendFee(bolt11, 40_000u)).doSuspendableAnswer { quote.await() }
        setSendState(SendUiState(payMethod = SendMethod.LIGHTNING, decodedInvoice = lightningInvoice(bolt11, 0u)))

        sut.setSendEvent(SendEvent.AmountMax(40_000u))
        sut.setSendEvent(SendEvent.EstimateMaxRoutingFee(bolt11, 40_000u))
        runCurrent()

        assertTrue(sut.sendUiState.value.awaitsSparkMaxFee)
        sut.sendEffect.test {
            sut.setSendEvent(SendEvent.AmountContinue)
            advanceUntilIdle()
            expectNoEvents()
        }
        quote.complete(Result.success(120u))
        advanceUntilIdle()
        assertFalse(sut.sendUiState.value.awaitsSparkMaxFee)
    }

    @Test
    fun `a delayed Max quote cannot update another invoice or a reopened Send`() = test {
        val bolt11 = "lnbcrt1maxfirst"
        val first = SendUiState(payMethod = SendMethod.LIGHTNING, decodedInvoice = lightningInvoice(bolt11, 0u))
        for (reopen in listOf(false, true)) {
            sut.showSheet(Sheet.Send())
            advanceUntilIdle()
            setSendState(first)
            val quote = CompletableDeferred<Result<ULong>>()
            whenever(lightningRepo.estimateMaxSendFee(bolt11, 1000u)).doSuspendableAnswer { quote.await() }
            sut.setSendEvent(SendEvent.EstimateMaxRoutingFee(bolt11, 1000u))
            runCurrent()
            if (reopen) {
                sut.hideSheet()
                sut.showSheet(Sheet.Send())
                advanceUntilIdle()
            }
            val nextInvoice = if (reopen) bolt11 else "lnbcrt1maxsecond"
            setSendState(first.copy(decodedInvoice = lightningInvoice(nextInvoice, 0u), estimatedRoutingFee = 10u))
            quote.complete(if (reopen) Result.failure(IllegalStateException("old quote")) else Result.success(76u))
            advanceUntilIdle()
            assertEquals(10uL, sut.sendUiState.value.estimatedRoutingFee)
        }
    }

    @Test
    fun `manual own USDT address explains why sending is blocked`() = test {
        if (!Env.isUsdtEnabled) return@test
        val address = "0x18503bD685aF84E6A7bC289898bAa1C3f5d8527E"
        usdtState.value = usdtState.value.copy(address = address)
        sut.showSheet(Sheet.Send())
        sut.setSendEvent(SendEvent.AddressChange(address.lowercase()))
        advanceUntilIdle()
        assertFalse(sut.sendUiState.value.isAddressInputValid)
        val toastCaptor = argumentCaptor<Toast>()
        verify(toastManager).enqueue(toastCaptor.capture())
        assertEquals("SelfPaymentToast", toastCaptor.lastValue.testTag)
        assertEquals(context.getString(R.string.usdt__error_self_send), toastCaptor.lastValue.description)
        verify(coreService, never()).decode(any())
        verify(usdtRepo, never()).quote(any(), any(), any(), any())
    }

    @Test
    fun `contact deeplink does not route when Paykit is disabled or wallet is missing`() = test {
        val intent = Intent(Intent.ACTION_VIEW, "bitkit://contact?pubky=$testPublicKey".toUri())
        sut.mainScreenEffect.test {
            sut.handleDeeplinkIntent(intent)
            advanceUntilIdle()
            expectNoEvents()

            enablePaykitUi()
            whenever(walletRepo.walletExists()).thenReturn(false)
            sut.handleDeeplinkIntent(intent)
            advanceUntilIdle()
            expectNoEvents()
        }
        verify(coreService, never()).decode(any())
    }

    @Test
    fun `invalid contact deeplink rejects without waiting for initialization or starting payment or auth`() = test {
        enablePaykitUi()
        val invalidLinks = listOf(
            "bitkit://contact",
            "bitkit://contact?pubky=$testPublicKey&pubky=$testPublicKey",
            "bitkit://contact/recovery-mode?pubky=$testPublicKey",
            "bitkit://contact?pubky=invalid",
            "bitkit://contact?pubky=bitcoin%3Abc1example",
            "bitkit://contact?pubky=pubkyauth%3A%2F%2Fsignin_grant",
        )
        whenever(pubkyRepo.awaitInitialization()).doSuspendableAnswer { awaitCancellation() }
        whenever(context.getString(R.string.other__scan_err_decoding)).thenReturn("Decoding Error")
        whenever(context.getString(R.string.other__scan__error__generic)).thenReturn("Unable to read data")
        sut.mainScreenEffect.test {
            invalidLinks.forEach { link ->
                settingsData.value = SettingsData(isPinEnabled = true)
                sut.resetIsAuthenticatedState()
                runCurrent()
                sut.handleDeeplinkIntent(Intent(Intent.ACTION_VIEW, link.toUri()))
                runCurrent()
                sut.setIsAuthenticated(true)
                advanceUntilIdle()
            }
            expectNoEvents()
        }
        assertNull(sut.currentSheet.value)
        verify(pubkyRepo, never()).awaitInitialization()
        verify(coreService, never()).decode(any())
        verify(lightningRepo, never()).setRecoveryMode(true)
        verify(pubkyRepo, never()).hasSecretKey()
        verify(toastManager, times(invalidLinks.size)).enqueue(
            check {
                assertEquals(Toast.ToastType.ERROR, it.type)
                assertEquals("Decoding Error", it.title)
                assertEquals("Unable to read data", it.description)
            }
        )
    }

    @Test
    fun `contact deeplink is dropped once the sign-in it waited for has ended`() = test {
        enablePaykitUi()
        advanceUntilIdle()
        sut.setIsAuthenticated(true)
        whenever(pubkyRepo.currentSignIn()).thenReturn(PubkySignIn(testPublicKey, generation = 1L))
        whenever(pubkyRepo.isCurrent(any())).thenReturn(false)

        sut.handleDeeplinkIntent(Intent(Intent.ACTION_VIEW, "bitkit://contact?pubky=$testPublicKey".toUri()))
        advanceUntilIdle()

        verify(pubkyRepo).isCurrent(any())
        verify(coreService, never()).decode(any())
        assertNull(sut.currentSheet.value)
    }

    @Test
    fun `contact deeplink is dropped when the sign-in changes after its wait, before it routes`() = test {
        enablePaykitUi()
        advanceUntilIdle()
        sut.setIsAuthenticated(true)
        whenever(pubkyRepo.contacts).thenReturn(MutableStateFlow(emptyList()))
        var current = PubkySignIn(testPublicKey, generation = 1L)
        whenever(pubkyRepo.currentSignIn()).thenAnswer { current }
        whenever(pubkyRepo.isCurrent(any())).thenReturn(true)
        // The wait's route check is the last step before the scan; the identity switches right after it.
        whenever { pubkyRepo.storedIdentityPublicKey() }.doSuspendableAnswer {
            current = PubkySignIn(testPublicKey, generation = 2L)
            null
        }

        sut.mainScreenEffect.test {
            sut.handleDeeplinkIntent(Intent(Intent.ACTION_VIEW, "bitkit://contact?pubky=$testPublicKey".toUri()))
            advanceUntilIdle()
            expectNoEvents()
        }

        verifyBlocking(pubkyRepo, times(1)) { storedIdentityPublicKey() }
        verify(coreService, never()).decode(any())
    }

    @Test
    fun `a scanned pubky key whose identity never initializes ends in the decoding error`() = test {
        enablePaykitUi()
        whenever(pubkyRepo.contacts).thenReturn(MutableStateFlow(emptyList()))
        whenever(pubkyRepo.awaitInitialization()).doSuspendableAnswer { awaitCancellation() }
        whenever(context.getString(R.string.other__scan_err_decoding)).thenReturn("Decoding Error")
        whenever(context.getString(R.string.other__scan__error__generic)).thenReturn("Unable to read data")

        sut.onScanResult(testPublicKey, routePubkyKeys = true)
        advanceUntilIdle()

        verify(toastManager).enqueue(check { assertEquals("Decoding Error", it.title) })
        verify(pubkyRepo, never()).contacts
    }

    @Test
    fun `contact deeplink that times out behind the lock shows nothing and tries again after the unlock`() = test {
        enablePaykitUi()
        advanceUntilIdle()
        sut.setIsAuthenticated(true)
        whenever(pubkyRepo.awaitInitialization()).doSuspendableAnswer { awaitCancellation() }

        sut.handleDeeplinkIntent(Intent(Intent.ACTION_VIEW, "bitkit://contact?pubky=$testPublicKey".toUri()))
        runCurrent()
        verify(pubkyRepo, times(1)).awaitInitialization()
        settingsData.value = SettingsData(isPinEnabled = true)
        sut.resetIsAuthenticatedState()
        advanceTimeBy(PubkyService.AUTHORIZATION_TIMEOUT.inWholeMilliseconds)
        runCurrent()

        verify(toastManager, never()).enqueue(any())
        sut.setIsAuthenticated(true)
        runCurrent()

        verify(pubkyRepo, times(2)).awaitInitialization()
        verify(toastManager, never()).enqueue(any())
    }

    @Test
    fun `contact deeplink that waits while the app locks shows nothing over the lock and tries again after unlock`() =
        test {
            enablePaykitUi()
            advanceUntilIdle()
            sut.setIsAuthenticated(true)
            val initialized = CompletableDeferred<Unit>()
            whenever(pubkyRepo.awaitInitialization()).doSuspendableAnswer { initialized.await() }
            whenever(pubkyRepo.contacts).thenReturn(MutableStateFlow(emptyList()))
            // The Ring toast this deferral also keeps off the lock screen can't show while
            // PaykitFeatureFlags.arePaymentsAvailable is off, so this covers the link's deferral alone.

            sut.handleDeeplinkIntent(Intent(Intent.ACTION_VIEW, "bitkit://contact?pubky=$testPublicKey".toUri()))
            runCurrent()
            settingsData.value = SettingsData(isPinEnabled = true)
            sut.resetIsAuthenticatedState()
            initialized.complete(Unit)
            runCurrent()

            verify(toastManager, never()).enqueue(any())
            sut.setIsAuthenticated(true)
            runCurrent()

            verify(pubkyRepo, times(2)).awaitInitialization()
        }

    @Test
    fun `manual address input rejects pubky when Paykit UI is disabled`() = test {
        isPaykitSwitchOn.value = false
        sut.setSendEvent(SendEvent.AddressChange(testPublicKey))
        advanceUntilIdle()

        assertEquals(testPublicKey, sut.sendUiState.value.addressInput)
        assertFalse(sut.sendUiState.value.isAddressInputValid)
        verify(coreService, never()).decode(any())
    }

    @Test
    fun `contact button routes to coming soon when Paykit UI is disabled`() = test {
        isPaykitSwitchOn.value = false
        sut.sendEffect.test {
            sut.setSendEvent(SendEvent.Contacts)

            assertEquals(SendEffect.NavigateToComingSoon, awaitItem())
        }
    }

    @Test
    fun `pubky auth deeplink is ignored when Paykit UI is disabled`() = test {
        val intent = Intent(Intent.ACTION_VIEW, "pubkyauth://auth?caps=/pub/paykit/v0/:rw".toUri())

        sut.handleDeeplinkIntent(intent)
        advanceUntilIdle()

        assertNull(sut.currentSheet.value)
        verify(pubkyRepo, never()).hasSecretKey()
    }

    @Test
    fun `new payment scan supersedes a cold pubky auth deeplink`() = test {
        enablePaykitUi()
        advanceUntilIdle()
        sut.setIsAuthenticated(true)
        val initialized = CompletableDeferred<Unit>()
        whenever(pubkyRepo.awaitInitialization()).doSuspendableAnswer { initialized.await() }
        whenever(pubkyRepo.hasSecretKey()).thenReturn(true)
        val bolt11 = "lnbcrt1replacementscan"
        stubLightningScan(bolt11 = bolt11, amountSats = 500u)
        balanceState.value = BalanceState(maxSendLightningSats = 100_000u)

        sut.handleDeeplinkIntent(Intent(Intent.ACTION_VIEW, "pubkyauth://signin_grant".toUri()))
        runCurrent()
        sut.onScanResult(bolt11)
        advanceUntilIdle()
        assertEquals(Sheet.Send(SendRoute.Confirm), sut.currentSheet.value)

        pubkyPublicKey.value = testPublicKey
        initialized.complete(Unit)
        advanceUntilIdle()

        assertEquals(Sheet.Send(SendRoute.Confirm), sut.currentSheet.value)
        assertEquals(bolt11, sut.sendUiState.value.addressInput)
        verify(pubkyRepo, never()).hasSecretKey()
        verify(toastManager, never()).enqueue(any())
    }

    @Test
    fun `received payments get their payers each time the payment requests change`() = test {
        advanceUntilIdle()
        verify(activityRepo, never()).backfillPaykitContacts()

        requestChanges.emit(Unit)
        advanceUntilIdle()

        verify(activityRepo).backfillPaykitContacts()
    }

    @Test
    fun `payment request prompts reset on a sign-out and a new sign-in, not on the session restored at launch`() =
        test {
            pubkySignIn.value = PubkySignIn(testPublicKey, 1L)
            advanceUntilIdle()
            verify(paymentRequestPresenter, never()).reset()

            // The same key signed in again, as a Ring adoption does, with no sign-out between.
            pubkySignIn.value = PubkySignIn(testPublicKey, 2L)
            advanceUntilIdle()
            verify(paymentRequestPresenter, times(1)).reset()

            pubkySignIn.value = null
            advanceUntilIdle()
            pubkySignIn.value = PubkySignIn(testPublicKey, 3L)
            advanceUntilIdle()
            verify(paymentRequestPresenter, times(2)).reset()
        }

    @Test
    fun `cold pubky auth deeplink stops when Paykit is disabled during initialization`() = test {
        enablePaykitUi()
        val initialized = CompletableDeferred<Unit>()
        whenever(pubkyRepo.awaitInitialization()).doSuspendableAnswer { initialized.await() }
        sut.handleDeeplinkIntent(Intent(Intent.ACTION_VIEW, "pubkyauth://signin_grant".toUri()))
        runCurrent()

        isPaykitEnabled.value = false
        pubkyPublicKey.value = testPublicKey
        initialized.complete(Unit)
        advanceUntilIdle()

        assertNull(sut.currentSheet.value)
        verify(pubkyRepo, never()).hasSecretKey()
        verify(toastManager, never()).enqueue(any())

        isPaykitEnabled.value = true
        advanceUntilIdle()

        assertNull(sut.currentSheet.value)
        verify(pubkyRepo, never()).hasSecretKey()
    }

    @Test
    fun `pubky auth deeplinks stop when wallet does not exist`() = test {
        enablePaykitUi()
        whenever(walletRepo.walletExists()).thenReturn(false)

        listOf(
            "pubkyauth://signin_grant?caps=/pub/paykit/v0/:rw",
            legacyAuthorizedSignupAuthUrl,
        ).forEach {
            sut.handleDeeplinkIntent(Intent(Intent.ACTION_VIEW, it.toUri()))
            advanceUntilIdle()

            assertNull(sut.currentSheet.value, it)
        }
        verify(pubkyRepo, never()).hasSecretKey()
        verify(pubkyRepo, never()).hasIdentity()
    }

    @Test
    fun `payment scheme wrapped pubky auth deeplinks preserve payment state without authorization`() = test {
        enablePaykitUi()
        pubkyPublicKey.value = testPublicKey
        whenever(pubkyRepo.hasSecretKey()).thenReturn(true)
        val paymentState = SendUiState(address = "existing-payment", amount = 1_000u)
        setSendState(paymentState)
        val authUrl = "pubkyauth://signin_grant?caps=/pub/paykit/v0/:rw&relay=https://relay&secret=request"
        val wrappedUrls = listOf("lightning", "LIGHTNING", "lnurl", "lnurlw", "lnurlc", "lnurlp")
            .map { "$it:$authUrl" } + "lightning:${authUrl.replace("signin_grant", "signin")}"

        wrappedUrls.forEach {
            sut.handleDeeplinkIntent(Intent(Intent.ACTION_VIEW, it.toUri()))
            advanceUntilIdle()

            assertNull(sut.currentSheet.value, it)
            assertEquals(paymentState, sut.sendUiState.value, it)
        }
        verify(pubkyRepo, never()).hasSecretKey()
        verify(coreService, never()).decode(any())
    }

    @Test
    fun `global scanner rejects payment scheme wrapped signup without an identity`() = test {
        enablePaykitUi()

        listOf(signupAuthUrl, legacyAuthorizedSignupAuthUrl, directSignupAuthUrl, legacyDirectSignupAuthUrl).forEach {
            sut.showScannerSheet()
            advanceUntilIdle()
            sut.onScannerSheetResult("lnurl:$it")
            advanceUntilIdle()

            assertNull(sut.currentSheet.value, it)
        }
        verify(pubkyRepo, never()).hasIdentity()
        verify(coreService, never()).decode(any())
    }

    @Test
    fun `send paste rejects pubky auth`() = test {
        val authUrl = directSignupAuthUrl
        val paymentState = SendUiState(address = "existing-payment", amount = 1_000u)
        val clipData = mock<ClipData>()
        val item = mock<ClipData.Item>()
        whenever(item.text).thenReturn(authUrl)
        whenever(clipData.getItemAt(0)).thenReturn(item)
        whenever(clipboardManager.primaryClip).thenReturn(clipData)
        sut.showSheet(Sheet.Send())
        setSendState(paymentState)
        advanceUntilIdle()

        sut.setSendEvent(SendEvent.Paste)
        advanceUntilIdle()

        assertEquals(Sheet.Send(), sut.currentSheet.value)
        assertEquals(paymentState, sut.sendUiState.value)
        verify(pubkyRepo, never()).hasSecretKey()
        verify(coreService, never()).decode(any())
        verify(toastManager).enqueue(any())
    }

    @Test
    fun `signup scan stops when secure identity storage is unavailable`() = test {
        enablePaykitUi()
        whenever(pubkyRepo.hasIdentity()).thenThrow(IllegalStateException("storage unavailable"))
        scanSignup()

        assertNull(sut.currentSheet.value)
        verify(toastManager).enqueue(any())
    }

    @Test
    fun `manual address input rejects pubky auth without decoding`() = test {
        val authUrl = "pubkyauth://auth?caps=/pub/paykit/v0/:rw"

        sut.setSendEvent(SendEvent.AddressChange(authUrl))
        advanceUntilIdle()

        assertEquals(authUrl, sut.sendUiState.value.addressInput)
        assertFalse(sut.sendUiState.value.isAddressInputValid)
        verify(coreService, never()).decode(any())
    }

    @Test
    fun `canSwitchWallet is false when amount exceeds lightning balance`() = test {
        balanceState.value = BalanceState(
            maxSendOnchainSats = 100_000u,
            maxSendLightningSats = 500u,
        )
        setUnifiedState(amount = 1000u)
        advanceUntilIdle()

        assertFalse(sut.sendUiState.value.canSwitchWallet)
    }

    @Test
    fun `switching to savings restores the scanned onchain amount over a typed one`() = test {
        balanceState.value = BalanceState(maxSendOnchainSats = 100_000u, maxSendLightningSats = 100_000u)
        setUnifiedState(amount = 5_000u, payMethod = SendMethod.LIGHTNING)
        setSendState(sut.sendUiState.value.copy(fixedOnchainAmount = 10_000u))

        sut.setSendEvent(SendEvent.PaymentMethodSwitch)
        advanceUntilIdle()

        assertEquals(SendMethod.ONCHAIN, sut.sendUiState.value.payMethod)
        assertEquals(10_000uL, sut.sendUiState.value.amount)
    }

    @Test
    fun `swipe after switching to savings opens manual coin selection`() = test {
        settingsData.value = SettingsData(coinSelectAuto = false)
        balanceState.value = BalanceState(
            maxSendOnchainSats = 100_000u,
            maxSendLightningSats = 100_000u,
        )
        setUnifiedState(amount = 1_000u, payMethod = SendMethod.LIGHTNING)
        sut.addTagToSelected("manual")

        sut.sendEffect.test {
            sut.setSendEvent(SendEvent.PaymentMethodSwitch)
            advanceUntilIdle()
            expectNoEvents()

            swipeToPay()
            assertEquals(SendEffect.NavigateToCoinSelection, awaitItem())
            assertEquals(SendMethod.ONCHAIN, sut.sendUiState.value.payMethod)
            assertEquals(1_000uL, sut.sendUiState.value.amount)
            assertEquals(persistentListOf("manual"), sut.sendUiState.value.selectedTags)
            assertNull(sut.sendUiState.value.selectedUtxos)
            assertFalse(sut.sendUiState.value.shouldConfirmPay)
        }
    }

    @Test
    fun `manual funding switch keeps amount entry and empty savings hardware cycle`() = test {
        settingsData.value = SettingsData(coinSelectAuto = false)
        balanceState.value = BalanceState(maxSendLightningSats = 100_000u)
        hwWallets.value = persistentListOf(hardwareWallet(fundingBalanceSats = 50_000uL))
        whenever(hwWalletRepo.maxSpendableFunding(any(), any(), any())).thenReturn(Result.success(48_000uL))
        whenever(hwWalletRepo.estimateFundingMiningFee(any(), any(), any(), any())).thenReturn(Result.success(250uL))

        for (amount in listOf(0uL, 1_000uL)) {
            setUnifiedState(amount = amount, payMethod = SendMethod.LIGHTNING)
            sut.sendEffect.test {
                sut.setSendEvent(SendEvent.PaymentMethodSwitch)
                advanceUntilIdle()

                assertEquals(SendMethod.ONCHAIN, sut.sendUiState.value.payMethod)
                assertEquals(amount, sut.sendUiState.value.amount)
                assertNull(sut.sendUiState.value.hardwareWalletId)
                assertFalse(sut.sendUiState.value.isAmountInputValid)
                expectNoEvents()

                sut.setSendEvent(SendEvent.PaymentMethodSwitch)
                advanceUntilIdle()

                assertEquals(HARDWARE_WALLET_ID, sut.sendUiState.value.hardwareWalletId)
                assertEquals(amount, sut.sendUiState.value.amount)
                expectNoEvents()
            }
        }
    }

    @Test
    fun `manual send requires coin selection before confirmation`() = test {
        settingsData.value = SettingsData(coinSelectAuto = false)
        balanceState.value = BalanceState(maxSendOnchainSats = 100_000u)
        setSendState(
            SendUiState(
                address = REGTEST_ADDRESS,
                amount = 1_000u,
                isAmountInputValid = true,
                payMethod = SendMethod.ONCHAIN,
            )
        )
        val selectedUtxos = persistentListOf(mock<SpendableUtxo>())

        sut.sendEffect.test {
            repeat(2) {
                swipeToPay()
                assertEquals(SendEffect.NavigateToCoinSelection, awaitItem())
                assertFalse(sut.sendUiState.value.shouldConfirmPay)
            }

            sut.setSendEvent(SendEvent.CoinSelectionContinue(selectedUtxos))
            assertEquals(SendEffect.NavigateToConfirm, awaitItem())
            sut.addTagToSelected("selected")
            swipeToPay()
            advanceUntilIdle()

            assertEquals(selectedUtxos, sut.sendUiState.value.selectedUtxos)
            assertTrue(sut.sendUiState.value.shouldConfirmPay)
            expectNoEvents()
        }
    }

    @Test
    fun `manual amount continue clears the previous coin selection`() = test {
        settingsData.value = SettingsData(coinSelectAuto = false)
        balanceState.value = BalanceState(maxSendOnchainSats = 100_000u)
        setSendState(
            SendUiState(
                address = REGTEST_ADDRESS,
                amount = 1_000u,
                selectedUtxos = persistentListOf(mock<SpendableUtxo>()),
            )
        )

        sut.sendEffect.test {
            sut.setSendEvent(SendEvent.AmountChange(2_000u))
            sut.setSendEvent(SendEvent.AmountContinue)

            assertEquals(SendEffect.NavigateToCoinSelection, awaitItem())
            assertEquals(2_000uL, sut.sendUiState.value.amount)
            assertNull(sut.sendUiState.value.selectedUtxos)
        }
    }

    @Test
    fun `automatic savings switch keeps preparing coins while tags change`() = test {
        val selectionStarted = CompletableDeferred<Unit>()
        val finishSelection = CompletableDeferred<Unit>()
        val selectedUtxos = persistentListOf(mock<SpendableUtxo>())
        whenever(lightningRepo.determineUtxosToSpend(any(), any())).doSuspendableAnswer {
            selectionStarted.complete(Unit)
            finishSelection.await()
            selectedUtxos
        }
        balanceState.value = BalanceState(
            maxSendOnchainSats = 100_000u,
            maxSendLightningSats = 100_000u,
        )
        setUnifiedState(amount = 1_000u, payMethod = SendMethod.LIGHTNING)

        sut.sendEffect.test {
            sut.setSendEvent(SendEvent.PaymentMethodSwitch)
            selectionStarted.await()
            sut.addTagToSelected("automatic")
            finishSelection.complete(Unit)
            advanceUntilIdle()
            swipeToPay()
            advanceUntilIdle()

            assertEquals(selectedUtxos, sut.sendUiState.value.selectedUtxos)
            assertEquals(persistentListOf("automatic"), sut.sendUiState.value.selectedTags)
            assertTrue(sut.sendUiState.value.shouldConfirmPay)
            expectNoEvents()
        }
    }

    @Test
    fun `reset dismissed or replaced send does not open pending coin selection`() = test {
        balanceState.value = BalanceState(
            maxSendOnchainSats = 100_000u,
            maxSendLightningSats = 100_000u,
        )
        for (action in listOf("reset", "dismiss", "replace")) {
            sut.showSheet(Sheet.Send(SendRoute.Confirm))
            advanceUntilIdle()
            setSendState(
                SendUiState(address = REGTEST_ADDRESS, amount = 1_000u, isAmountInputValid = true)
            )
            val settingsReadStarted = CompletableDeferred<Unit>()
            val finishSettingsRead = CompletableDeferred<Unit>()
            var holdNextRead = true
            whenever(settingsStore.data).thenReturn(
                flow {
                    if (holdNextRead) {
                        holdNextRead = false
                        settingsReadStarted.complete(Unit)
                        finishSettingsRead.await()
                    }
                    emit(SettingsData(coinSelectAuto = false))
                }
            )

            sut.sendEffect.test {
                swipeToPay()
                settingsReadStarted.await()
                when (action) {
                    "reset" -> sut.resetSendState()
                    "dismiss" -> sut.hideSheet()
                    "replace" -> sut.showSheet(Sheet.Send(SendRoute.Recipient))
                }
                advanceUntilIdle()
                finishSettingsRead.complete(Unit)
                advanceUntilIdle()

                assertFalse(sut.sendUiState.value.shouldConfirmPay)
                expectNoEvents()
            }
        }
    }

    @Test
    fun `funding changes abandon a swipe waiting for coin selection settings`() = test {
        balanceState.value = BalanceState(
            maxSendOnchainSats = 100_000u,
            maxSendLightningSats = 100_000u,
        )
        whenever(hwWalletRepo.maxSpendableFunding(any(), any(), any())).thenReturn(Result.success(48_000uL))
        whenever(hwWalletRepo.estimateFundingMiningFee(any(), any(), any(), any())).thenReturn(Result.success(250uL))

        for (coinSelectAuto in listOf(false, true)) {
            for (destination in listOf("spending", "hardware", "savings")) {
                hwWallets.value = if (destination == "hardware") {
                    persistentListOf(hardwareWallet(fundingBalanceSats = 50_000uL))
                } else {
                    persistentListOf()
                }
                setSendState(
                    SendUiState(
                        address = REGTEST_ADDRESS,
                        amount = 1_000u,
                        isUnified = true,
                        isAmountInputValid = true,
                    )
                )
                advanceUntilIdle()
                val settingsReadStarted = CompletableDeferred<Unit>()
                val finishSettingsRead = CompletableDeferred<Unit>()
                var holdNextRead = true
                whenever(settingsStore.data).thenReturn(
                    flow {
                        if (holdNextRead) {
                            holdNextRead = false
                            settingsReadStarted.complete(Unit)
                            finishSettingsRead.await()
                        }
                        emit(SettingsData(coinSelectAuto = coinSelectAuto))
                    }
                )

                sut.sendEffect.test {
                    swipeToPay()
                    settingsReadStarted.await()
                    repeat(if (destination == "savings") 2 else 1) {
                        sut.setSendEvent(SendEvent.PaymentMethodSwitch)
                        advanceUntilIdle()
                    }
                    val current = sut.sendUiState.value
                    assertEquals(
                        if (destination == "spending") SendMethod.LIGHTNING else SendMethod.ONCHAIN,
                        current.payMethod,
                    )
                    assertEquals(HARDWARE_WALLET_ID.takeIf { destination == "hardware" }, current.hardwareWalletId)

                    finishSettingsRead.complete(Unit)
                    advanceUntilIdle()

                    assertFalse(sut.sendUiState.value.shouldConfirmPay)
                    expectNoEvents()
                }
            }
        }
    }

    @Test
    fun `switch from lightning to onchain resets confirmedWarnings`() = test {
        balanceState.value = BalanceState(
            maxSendOnchainSats = 100_000u,
            maxSendLightningSats = 100_000u,
        )
        sut.setIsAuthenticated(true)
        setUnifiedState(amount = 1000u, payMethod = SendMethod.LIGHTNING)
        sut.setSendEvent(SendEvent.ConfirmAmountWarning(SanityWarning.VALUE_OVER_100_USD))
        advanceUntilIdle()

        assertTrue(sut.sendUiState.value.confirmedWarnings.isNotEmpty())

        sut.setSendEvent(SendEvent.PaymentMethodSwitch)
        advanceUntilIdle()

        assertTrue(sut.sendUiState.value.confirmedWarnings.isEmpty())
    }

    @Test
    fun `switch from onchain to lightning resets lightning fee`() = test {
        balanceState.value = BalanceState(
            maxSendOnchainSats = 100_000u,
            maxSendLightningSats = 100_000u,
        )
        setUnifiedState(amount = 1000u, payMethod = SendMethod.ONCHAIN)
        advanceUntilIdle()

        sut.setSendEvent(SendEvent.PaymentMethodSwitch)
        assertFalse(sut.sendUiState.value.isFundingSourceLoading)
        advanceUntilIdle()

        assertEquals(SendMethod.LIGHTNING, sut.sendUiState.value.payMethod)
        assertEquals(0, sut.sendUiState.value.lightningFeeSats)
    }

    @Test
    fun `switch does nothing when not unified`() = test {
        sut.setSendEvent(SendEvent.AmountChange(1000u))
        advanceUntilIdle()

        val before = sut.sendUiState.value.payMethod
        sut.setSendEvent(SendEvent.PaymentMethodSwitch)
        advanceUntilIdle()

        assertEquals(before, sut.sendUiState.value.payMethod)
    }

    @Test
    fun `normal onchain send can switch from savings to Trezor`() = test {
        val exactAvailableStarted = CompletableDeferred<Unit>()
        val finishExactAvailable = CompletableDeferred<Unit>()
        val feeEstimateStarted = CompletableDeferred<Unit>()
        val finishFeeEstimate = CompletableDeferred<Unit>()
        hwWallets.value = persistentListOf(hardwareWallet(fundingBalanceSats = 50_000uL))
        whenever { hwWalletRepo.maxSpendableFunding(any(), any(), any()) }
            .doSuspendableAnswer {
                exactAvailableStarted.complete(Unit)
                finishExactAvailable.await()
                Result.success(48_000uL)
            }
        whenever { hwWalletRepo.estimateFundingMiningFee(any(), any(), any(), any()) }
            .doSuspendableAnswer {
                feeEstimateStarted.complete(Unit)
                finishFeeEstimate.await()
                Result.success(250uL)
            }
        balanceState.value = BalanceState(maxSendOnchainSats = 10_000uL)
        setSendState(
            SendUiState(
                address = REGTEST_ADDRESS,
                amount = 1_000uL,
                payMethod = SendMethod.ONCHAIN,
                speed = TransactionSpeed.Medium,
                feeRates = FeeRates(fast = 5u, mid = 3u, slow = 1u),
            )
        )
        sut.setSendEvent(SendEvent.AmountChange(1_000uL))
        advanceUntilIdle()

        assertTrue(sut.sendUiState.value.canSwitchFundingSource)

        sut.setSendEvent(SendEvent.PaymentMethodSwitch)
        exactAvailableStarted.await()

        assertTrue(sut.sendUiState.value.isFundingSourceLoading)
        assertTrue(sut.sendUiState.value.onchainFeeUi.isLoading)
        assertEquals(HARDWARE_WALLET_ID, sut.sendUiState.value.hardwareWalletId)
        assertEquals("Trezor", sut.sendUiState.value.hardwareWalletName)
        assertEquals(46_400uL, sut.sendUiState.value.hardwareAvailableSats)

        sut.setSendEvent(SendEvent.PaymentMethodSwitch)
        finishExactAvailable.complete(Unit)
        feeEstimateStarted.await()

        assertTrue(sut.sendUiState.value.isFundingSourceLoading)

        finishFeeEstimate.complete(Unit)
        advanceUntilIdle()

        assertFalse(sut.sendUiState.value.isFundingSourceLoading)
        assertEquals(48_000uL, sut.sendUiState.value.hardwareAvailableSats)
        assertEquals(SendMethod.ONCHAIN, sut.sendUiState.value.payMethod)
        verify(hwWalletRepo, times(1)).maxSpendableFunding(any(), any(), any())
    }

    @Test
    fun `source switch from hw wallet keeps valid state while refreshing`() = test {
        val feeEstimateStarted = CompletableDeferred<Unit>()
        val finishFeeEstimate = CompletableDeferred<Unit>()
        hwWallets.value = persistentListOf(hardwareWallet(fundingBalanceSats = 50_000uL))
        whenever { lightningRepo.calculateTotalFee(any(), anyOrNull(), any(), anyOrNull(), anyOrNull(), any()) }
            .doSuspendableAnswer {
                feeEstimateStarted.complete(Unit)
                finishFeeEstimate.await()
                Result.success(100uL)
            }
        balanceState.value = BalanceState(maxSendOnchainSats = 100_000uL)
        setSendState(
            SendUiState(
                address = REGTEST_ADDRESS,
                amount = 1_000uL,
                isAmountInputValid = true,
                hardwareWalletId = HARDWARE_WALLET_ID,
                hardwareWalletName = "Trezor",
                hardwareAvailableSats = 50_000uL,
                payMethod = SendMethod.ONCHAIN,
                feeRates = FeeRates(fast = 5u, mid = 3u, slow = 1u),
            )
        )

        sut.setSendEvent(SendEvent.PaymentMethodSwitch)
        feeEstimateStarted.await()

        assertNull(sut.sendUiState.value.hardwareWalletId)
        assertFalse(sut.sendUiState.value.isFundingSourceLoading)
        assertTrue(sut.sendUiState.value.isAmountInputValid)

        finishFeeEstimate.complete(Unit)
        advanceUntilIdle()

        assertFalse(sut.sendUiState.value.isFundingSourceLoading)
        assertTrue(sut.sendUiState.value.isAmountInputValid)
    }

    @Test
    fun `invalid funding source cannot start confirmation`() = test {
        setSendState(
            SendUiState(
                address = REGTEST_ADDRESS,
                amount = 1_000uL,
                isAmountInputValid = false,
                hardwareWalletId = HARDWARE_WALLET_ID,
                hardwareAvailableSats = 100_000uL,
                payMethod = SendMethod.ONCHAIN,
            )
        )

        swipeToPay()
        advanceUntilIdle()

        assertFalse(sut.sendUiState.value.shouldConfirmPay)
    }

    @Test
    fun `hardware confirmation keeps fees loading while recovery is checked`() = test {
        val readStarted = CompletableDeferred<Unit>()
        val finishRead = CompletableDeferred<Unit>()
        var initialFeeEstimated = false
        var holdRead = true
        whenever { hwWalletRepo.estimateFundingMiningFee(any(), any(), any(), any()) }.doSuspendableAnswer {
            initialFeeEstimated = true
            Result.success(250uL)
        }
        whenever { backupRepo.hasPendingWalletRestore() }.doSuspendableAnswer {
            if (initialFeeEstimated && !sut.sendUiState.value.isLoading && holdRead) {
                holdRead = false
                readStarted.complete(Unit)
                finishRead.await()
            }
            false
        }
        setSendState(
            SendUiState(
                address = REGTEST_ADDRESS,
                amount = 1_000uL,
                isAmountInputValid = true,
                hardwareWalletId = HARDWARE_WALLET_ID,
                hardwareAvailableSats = 50_000uL,
                payMethod = SendMethod.ONCHAIN,
                speed = TransactionSpeed.Medium,
                feeRates = FeeRates(fast = 5u, mid = 3u, slow = 1u),
            )
        )

        sut.sendEffect.test {
            sut.setSendEvent(SendEvent.AmountContinue)
            readStarted.await()
            assertEquals(SendEffect.NavigateToConfirm, awaitItem())
            assertFalse(sut.sendUiState.value.isLoading)
            assertTrue(
                sut.sendUiState.value.onchainFeeUi.isLoading,
                "Confirmation fee must stay loading during recovery"
            )

            finishRead.complete(Unit)
            advanceUntilIdle()

            assertFalse(sut.sendUiState.value.onchainFeeUi.isLoading)
            assertEquals(250L, sut.sendUiState.value.onchainFeeUi.sats)
        }
    }

    @Test
    fun `refused hardware fee refresh ends loading and can be retried`() = test {
        val refusals = listOf(Result.success(true), Result.failure(IllegalStateException("marker unreadable")))
        for ((refusal, availableAtRefusal) in refusals.flatMap { listOf(it to 50_000uL, it to 48_000uL) }) {
            val readStarted = CompletableDeferred<Unit>()
            val finishRead = CompletableDeferred<Unit>()
            var recoveryClear = false
            var refuseAfterEstimate = false
            var feeEstimated = false
            whenever { backupRepo.hasPendingWalletRestore() }.doSuspendableAnswer {
                if (!recoveryClear &&
                    (sut.sendUiState.value.hardwareAvailableSats == availableAtRefusal || refuseAfterEstimate) &&
                    (!refuseAfterEstimate || feeEstimated)
                ) {
                    readStarted.complete(Unit)
                    finishRead.await()
                    refusal.getOrThrow()
                } else {
                    false
                }
            }
            whenever { hwWalletRepo.maxSpendableFunding(any(), any(), any()) }
                .thenReturn(Result.success(48_000uL))
            whenever { hwWalletRepo.estimateFundingMiningFee(any(), any(), any(), any()) }
                .doSuspendableAnswer {
                    feeEstimated = true
                    Result.success(250uL)
                }
            setSendState(
                SendUiState(
                    address = REGTEST_ADDRESS,
                    amount = 1_000uL,
                    isAmountInputValid = true,
                    hardwareWalletId = HARDWARE_WALLET_ID,
                    hardwareAvailableSats = 50_000uL,
                    payMethod = SendMethod.ONCHAIN,
                    feeRates = FeeRates(fast = 5u, mid = 3u, slow = 1u),
                    onchainFeeUi = OnchainFeeUi(sats = 100L),
                )
            )

            sut.setTransactionSpeed(TransactionSpeed.Fast)
            readStarted.await()
            assertTrue(sut.sendUiState.value.onchainFeeUi.isLoading)

            finishRead.complete(Unit)
            advanceUntilIdle()

            assertFalse(sut.sendUiState.value.onchainFeeUi.isLoading)
            assertNull(sut.sendUiState.value.onchainFeeUi.sats)
            assertFalse(sut.sendUiState.value.isHardwareFeeReady)
            sut.sendEffect.test {
                swipeToPay()
                sut.setSendEvent(SendEvent.PayConfirmed)
                advanceUntilIdle()
                assertFalse(sut.sendUiState.value.shouldConfirmPay)
                assertEquals(SendEffect.ReviewAgain, awaitItem())
                expectNoEvents()

                sut.setSendEvent(SendEvent.SpeedAndFee)
                advanceUntilIdle()
                assertFalse(sut.sendUiState.value.onchainFeeUi.isLoading)
                assertFalse(sut.sendUiState.value.isHardwareFeeReady)
                expectNoEvents()

                refuseAfterEstimate = true
                sut.setSendEvent(SendEvent.SpeedAndFee)
                advanceUntilIdle()
                assertTrue(feeEstimated)
                assertFalse(sut.sendUiState.value.onchainFeeUi.isLoading)
                assertNull(sut.sendUiState.value.onchainFeeUi.sats)
                assertFalse(sut.sendUiState.value.isHardwareFeeReady)
                expectNoEvents()

                recoveryClear = true
                sut.setSendEvent(SendEvent.SpeedAndFee)
                advanceUntilIdle()

                assertEquals(SendEffect.NavigateToFee, awaitItem())
                assertFalse(sut.sendUiState.value.onchainFeeUi.isLoading)
                assertEquals(250L, sut.sendUiState.value.onchainFeeUi.sats)
                assertTrue(sut.sendUiState.value.isHardwareFeeReady)
            }
        }
    }

    @Test
    fun `superseded hardware fee refresh cannot clear newer loading`() = test {
        for ((feeRow, preliminary) in listOf(false to false, true to false, false to true)) {
            val firstRead = CompletableDeferred<Unit>()
            val finishFirst = CompletableDeferred<Unit>()
            val secondRead = CompletableDeferred<Unit>()
            val finishSecond = CompletableDeferred<Unit>()
            var reads = 0
            var availableSats = if (feeRow) 50_000uL else 48_000uL
            whenever { hwWalletRepo.maxSpendableFunding(any(), any(), any()) }
                .doSuspendableAnswer { Result.success(availableSats) }
            whenever { backupRepo.hasPendingWalletRestore() }.doSuspendableAnswer {
                if (!preliminary && sut.sendUiState.value.hardwareAvailableSats != availableSats) {
                    return@doSuspendableAnswer false
                }
                when (reads++) {
                    0 -> withContext(NonCancellable) {
                        firstRead.complete(Unit)
                        finishFirst.await()
                        true
                    }
                    1 -> {
                        secondRead.complete(Unit)
                        finishSecond.await()
                        false
                    }
                    else -> false
                }
            }
            whenever { hwWalletRepo.estimateFundingMiningFee(any(), any(), any(), any()) }
                .thenReturn(Result.success(250uL))
            setSendState(
                SendUiState(
                    address = REGTEST_ADDRESS,
                    amount = 1_000uL,
                    hardwareWalletId = HARDWARE_WALLET_ID,
                    hardwareAvailableSats = 50_000uL,
                    payMethod = SendMethod.ONCHAIN,
                    feeRates = FeeRates(fast = 5u, mid = 3u, slow = 1u),
                )
            )

            if (feeRow) sut.setSendEvent(SendEvent.SpeedAndFee) else sut.setTransactionSpeed(TransactionSpeed.Fast)
            firstRead.await()
            availableSats = 46_000uL
            sut.setTransactionSpeed(TransactionSpeed.Medium)
            secondRead.await()
            sut.sendEffect.test {
                finishFirst.complete(Unit)
                advanceUntilIdle()

                assertTrue(sut.sendUiState.value.onchainFeeUi.isLoading)
                finishSecond.complete(Unit)
                advanceUntilIdle()

                assertFalse(sut.sendUiState.value.onchainFeeUi.isLoading)
                assertEquals(250L, sut.sendUiState.value.onchainFeeUi.sats)
                expectNoEvents()
            }
        }
    }

    @Test
    fun `obsolete hardware fee refresh preserves replacement send state`() = test {
        for ((feeRow, preliminary) in listOf(false to false, true to false, false to true)) {
            for (replaceWallet in listOf(false, true)) {
                val readStarted = CompletableDeferred<Unit>()
                val finishRead = CompletableDeferred<Unit>()
                var holdRead = true
                whenever { hwWalletRepo.maxSpendableFunding(any(), any(), any()) }
                    .thenReturn(Result.success(48_000uL))
                whenever { backupRepo.hasPendingWalletRestore() }.doSuspendableAnswer {
                    val availableAtRead = if (feeRow || preliminary) 50_000uL else 48_000uL
                    if (holdRead && sut.sendUiState.value.hardwareAvailableSats == availableAtRead) {
                        holdRead = false
                        readStarted.complete(Unit)
                        finishRead.await()
                        true
                    } else {
                        false
                    }
                }
                setSendState(
                    SendUiState(
                        address = REGTEST_ADDRESS,
                        amount = 1_000uL,
                        hardwareWalletId = HARDWARE_WALLET_ID,
                        hardwareAvailableSats = 50_000uL,
                        payMethod = SendMethod.ONCHAIN,
                    )
                )

                if (feeRow) sut.setSendEvent(SendEvent.SpeedAndFee) else sut.setTransactionSpeed(TransactionSpeed.Fast)
                readStarted.await()
                if (replaceWallet) walletGeneration++ else assertTrue(sut.resetSendState())
                val replacement = SendUiState(onchainFeeUi = OnchainFeeUi(sats = 99L, isLoading = true))
                setSendState(replacement)
                sut.sendEffect.test {
                    finishRead.complete(Unit)
                    advanceUntilIdle()

                    assertEquals(replacement.copy(session = sut.sendUiState.value.session), sut.sendUiState.value)
                    expectNoEvents()
                }
            }
        }
    }

    @Test
    fun `successful fee refresh navigation respects replacement ownership`() = test {
        whenever { hwWalletRepo.maxSpendableFunding(any(), any(), any()) }
            .thenReturn(Result.success(48_000uL))
        for (feeRow in listOf(true, false)) {
            for (replacement in listOf("send", "wallet", "refresh", "none")) {
                var estimates = 0
                var replacementQueued = false
                whenever { hwWalletRepo.estimateFundingMiningFee(any(), any(), any(), any()) }
                    .doSuspendableAnswer {
                        estimates++
                        Result.success(250uL)
                    }
                whenever { backupRepo.hasPendingWalletRestore() }.doSuspendableAnswer {
                    if (estimates == 3 && !replacementQueued) {
                        replacementQueued = true
                        launch(Dispatchers.Main) {
                            assertEquals(250L, sut.sendUiState.value.onchainFeeUi.sats)
                            when (replacement) {
                                "send" -> assertTrue(sut.resetSendState())
                                "wallet" -> walletGeneration++
                                "refresh" -> sut.setTransactionSpeed(TransactionSpeed.Fast)
                            }
                        }
                    }
                    false
                }
                setSendState(
                    SendUiState(
                        address = REGTEST_ADDRESS,
                        amount = 1_000uL,
                        hardwareWalletId = HARDWARE_WALLET_ID,
                        hardwareAvailableSats = 50_000uL,
                        payMethod = SendMethod.ONCHAIN,
                        feeRates = FeeRates(fast = 5u, mid = 3u, slow = 1u),
                    )
                )

                Dispatchers.setMain(StandardTestDispatcher(testScheduler))
                try {
                    sut.sendEffect.test {
                        val event = if (feeRow) {
                            SendEvent.SpeedAndFee
                        } else {
                            SendEvent.CoinSelectionContinue(listOf(mock()))
                        }
                        sut.setSendEvent(event)
                        advanceUntilIdle()

                        assertTrue(replacementQueued)
                        if (replacement == "none") {
                            assertEquals(
                                if (feeRow) SendEffect.NavigateToFee else SendEffect.NavigateToConfirm,
                                awaitItem()
                            )
                        } else if (replacement == "refresh") {
                            assertEquals(SendEffect.PopBack(SendRoute.Confirm), awaitItem())
                        }
                        expectNoEvents()
                    }
                } finally {
                    Dispatchers.setMain(testDispatcher)
                }
            }
        }
    }

    @Test
    fun `missing hardware fee does not block confirmation`() = test {
        settingsData.value = SettingsData(coinSelectAuto = false)
        whenever(currencyRepo.convertSatsToFiat(any(), anyOrNull())).thenReturn(
            Result.success(
                ConvertedAmount(
                    value = BigDecimal.ZERO,
                    formatted = "0.00",
                    symbol = "$",
                    currency = USD,
                    flag = "",
                    sats = 1_000,
                )
            )
        )
        setSendState(
            SendUiState(
                address = REGTEST_ADDRESS,
                amount = 1_000uL,
                isAmountInputValid = true,
                hardwareWalletId = HARDWARE_WALLET_ID,
                hardwareAvailableSats = 100_000uL,
                payMethod = SendMethod.ONCHAIN,
                onchainFeeUi = OnchainFeeUi(sats = null),
            )
        )

        applyRetainedStatus(HwRetainedSendStatus.None)
        swipeToPay()
        advanceUntilIdle()

        assertTrue(sut.sendUiState.value.shouldConfirmPay)
        sut.sendEffect.test {
            sut.setSendEvent(SendEvent.PayConfirmed)
            assertEquals(SendEffect.NavigateToHardwareSign(sut.sendUiState.value.session), awaitItem())
        }
    }

    @Test
    fun `a blocking retained send warns before every other sanity check`() = test {
        stubRetainedReviewFiatValue()
        setSendState(retainedReviewState().copy(hardwareAvailableSats = 1_000uL))
        applyRetainedStatus(HwRetainedSendStatus.Blocking)

        swipeToPay()
        advanceUntilIdle()

        assertEquals(SanityWarning.RETAINED_HARDWARE_SEND, sut.sendUiState.value.showSanityWarningDialog)
        assertFalse(sut.sendUiState.value.shouldConfirmPay)

        sut.setSendEvent(SendEvent.ConfirmAmountWarning(SanityWarning.RETAINED_HARDWARE_SEND))
        advanceUntilIdle()

        assertEquals(SanityWarning.OVER_HALF_BALANCE, sut.sendUiState.value.showSanityWarningDialog)
    }

    @Test
    fun `cancelling the retained send warning stays on the review without consent`() = test {
        stubRetainedReviewFiatValue()
        setSendState(retainedReviewState())
        applyRetainedStatus(HwRetainedSendStatus.Blocking)

        sut.sendEffect.test {
            swipeToPay()
            advanceUntilIdle()
            assertEquals(SanityWarning.RETAINED_HARDWARE_SEND, sut.sendUiState.value.showSanityWarningDialog)

            sut.setSendEvent(SendEvent.DismissAmountWarning)
            advanceUntilIdle()

            assertNull(sut.sendUiState.value.showSanityWarningDialog)
            assertFalse(sut.sendUiState.value.shouldConfirmPay)
            assertNull(sut.sendUiState.value.retainedSendToReplace)
            assertTrue(sut.sendUiState.value.needsRetainedSendWarning)
            expectNoEvents()

            swipeToPay()
            advanceUntilIdle()
            assertEquals(SanityWarning.RETAINED_HARDWARE_SEND, sut.sendUiState.value.showSanityWarningDialog)
            expectNoEvents()
        }
    }

    @Test
    fun `consent to replace a retained send does not carry to another wallet address or amount`() = test {
        stubRetainedReviewFiatValue()
        val changes = listOf<(SendUiState) -> SendUiState>(
            { it.copy(hardwareWalletId = "another-wallet") },
            { it.copy(address = "bcrt1qother") },
            { it.copy(amount = 2_000uL) },
        )
        for (change in changes) {
            setSendState(retainedReviewState())
            applyRetainedStatus(HwRetainedSendStatus.Blocking)
            swipeToPay()
            advanceUntilIdle()
            sut.setSendEvent(SendEvent.ConfirmAmountWarning(SanityWarning.RETAINED_HARDWARE_SEND))
            advanceUntilIdle()
            assertEquals(HARDWARE_WALLET_ID, sut.sendUiState.value.retainedSendToReplace)

            setSendState(change(sut.sendUiState.value).copy(shouldConfirmPay = false))

            assertNull(sut.sendUiState.value.retainedSendToReplace)
            assertTrue(sut.sendUiState.value.isRetainedSendCheckPending)

            applyRetainedStatus(HwRetainedSendStatus.Blocking)

            assertNull(sut.sendUiState.value.retainedSendToReplace)
            assertTrue(sut.sendUiState.value.needsRetainedSendWarning)
            swipeToPay()
            advanceUntilIdle()
            assertEquals(SanityWarning.RETAINED_HARDWARE_SEND, sut.sendUiState.value.showSanityWarningDialog)
        }
    }

    @Test
    fun `consent to replace a retained send is handed over once to the sign flow`() = test {
        stubRetainedReviewFiatValue()
        setSendState(retainedReviewState())
        applyRetainedStatus(HwRetainedSendStatus.Blocking)
        swipeToPay()
        advanceUntilIdle()
        sut.setSendEvent(SendEvent.ConfirmAmountWarning(SanityWarning.RETAINED_HARDWARE_SEND))
        advanceUntilIdle()
        assertEquals(HARDWARE_WALLET_ID, sut.sendUiState.value.retainedSendToReplace)

        // Returning from the PIN screen reads the same record again, before anything was signed.
        applyRetainedStatus(HwRetainedSendStatus.Blocking)
        assertEquals(HARDWARE_WALLET_ID, sut.sendUiState.value.retainedSendToReplace)

        sut.consumeRetainedSendConsent()

        assertNull(sut.sendUiState.value.retainedSendToReplace)
        assertFalse(SanityWarning.RETAINED_HARDWARE_SEND in sut.sendUiState.value.confirmedWarnings)
        assertTrue(sut.sendUiState.value.isRetainedSendCheckPending)

        setSendState(sut.sendUiState.value.copy(shouldConfirmPay = false, showSanityWarningDialog = null))
        applyRetainedStatus(HwRetainedSendStatus.Blocking)

        assertNull(sut.sendUiState.value.retainedSendToReplace)
        assertTrue(sut.sendUiState.value.needsRetainedSendWarning)
        swipeToPay()
        advanceUntilIdle()
        assertEquals(SanityWarning.RETAINED_HARDWARE_SEND, sut.sendUiState.value.showSanityWarningDialog)
        assertFalse(sut.sendUiState.value.shouldConfirmPay)
    }

    @Test
    fun `a near-max retained payment reaches its review without composing`() = test {
        stubRetainedRecord()
        whenever(hwWalletRepo.estimateFundingMiningFee(any(), any(), any(), any()))
            .thenReturn(Result.failure(AppError("insufficient funds")))
        setSendState(nearMaxRetainedState())

        sut.setSendEvent(SendEvent.AmountChange(RETAINED_AMOUNT_SATS))
        advanceUntilIdle()
        assertTrue(sut.sendUiState.value.isAmountInputValid)

        sut.sendEffect.test {
            sut.setSendEvent(SendEvent.AmountContinue)
            advanceUntilIdle()
            assertEquals(SendEffect.NavigateToConfirm, awaitItem())
        }

        verify(hwWalletRepo, never()).estimateFundingMiningFee(any(), any(), any(), any())
        val state = sut.sendUiState.value
        assertTrue(state.isRetainedHardwarePayment)
        assertEquals(TransactionSpeed.Custom(RETAINED_RETRY.feeRate.toUInt()), state.speed)
        assertEquals(OnchainFeeUi(FeeRate.CUSTOM, RETAINED_RETRY.miningFeeSats.toLong()), state.onchainFeeUi)
        assertFalse(state.isRetainedSendCheckPending)
    }

    @Test
    fun `a payment that does not match the retained send still composes and can fail`() = test {
        stubRetainedRecord()
        whenever(hwWalletRepo.estimateFundingMiningFee(any(), any(), any(), any()))
            .thenReturn(Result.failure(AppError("insufficient funds")))
        val changes = listOf<(SendUiState) -> SendUiState>(
            { it.copy(amount = 40_000uL) },
            { it.copy(address = "bcrt1qother", amount = 40_000uL) },
        )
        for (change in changes) {
            clearInvocations(hwWalletRepo)
            val state = change(nearMaxRetainedState())
            setSendState(state)

            sut.setSendEvent(SendEvent.AmountChange(state.amount))
            advanceUntilIdle()
            assertTrue(sut.sendUiState.value.isAmountInputValid)

            sut.sendEffect.test {
                sut.setSendEvent(SendEvent.AmountContinue)
                advanceUntilIdle()
                expectNoEvents()
            }

            verify(hwWalletRepo).estimateFundingMiningFee(any(), any(), any(), any())
            assertFalse(sut.sendUiState.value.isRetainedHardwarePayment)
        }

        setSendState(nearMaxRetainedState())
        sut.setSendEvent(SendEvent.AmountChange(RETAINED_AMOUNT_SATS - 1uL))
        advanceUntilIdle()
        assertFalse(sut.sendUiState.value.isAmountInputValid)

        setSendState(nearMaxRetainedState().copy(address = "bcrt1qother"))
        sut.setSendEvent(SendEvent.AmountChange(RETAINED_AMOUNT_SATS))
        advanceUntilIdle()
        assertFalse(sut.sendUiState.value.isAmountInputValid)
    }

    @Test
    fun `a refused retained retry gets no amount or fee exception`() = test {
        stubRetainedRecord(retryWasRefused = true)
        setSendState(nearMaxRetainedState())

        sut.setSendEvent(SendEvent.AmountChange(RETAINED_AMOUNT_SATS))
        sut.refreshRetainedRetryAmount()
        advanceUntilIdle()

        assertFalse(sut.sendUiState.value.isAmountInputValid)
        assertNull(sut.sendUiState.value.retainedRetryAmountSats)
    }

    @Test
    fun `an observed retained send gets no amount or fee exception`() = test {
        stubRetainedRecord(observed = true)
        whenever(hwWalletRepo.estimateFundingMiningFee(any(), any(), any(), any()))
            .thenReturn(Result.failure(AppError("insufficient funds")))
        setSendState(nearMaxRetainedState())

        sut.setSendEvent(SendEvent.AmountChange(RETAINED_AMOUNT_SATS))
        sut.refreshRetainedRetryAmount()
        advanceUntilIdle()

        assertFalse(sut.sendUiState.value.isAmountInputValid)
        assertNull(sut.sendUiState.value.retainedRetryAmountSats)

        sut.setSendEvent(SendEvent.AmountContinue)
        advanceUntilIdle()

        verify(hwWalletRepo).estimateFundingMiningFee(any(), any(), any(), any())
        assertFalse(sut.sendUiState.value.isRetainedHardwarePayment)
    }

    @Test
    fun `a shop payment never reads the retained send record`() = test {
        stubRetainedRecord()
        whenever(hwWalletRepo.estimateFundingMiningFee(any(), any(), any(), any()))
            .thenReturn(Result.failure(AppError("insufficient funds")))
        setSendState(
            nearMaxRetainedState().copy(
                contactPaymentId = "request",
            )
        )

        sut.setSendEvent(SendEvent.AmountChange(RETAINED_AMOUNT_SATS))
        sut.refreshRetainedRetryAmount()
        advanceUntilIdle()
        assertFalse(sut.sendUiState.value.isAmountInputValid)
        assertNull(sut.sendUiState.value.retainedRetryAmountSats)

        sut.setSendEvent(SendEvent.AmountContinue)
        advanceUntilIdle()

        verify(hwWalletRepo).estimateFundingMiningFee(any(), any(), any(), any())
        verify(hwRetainedSendRepo, never()).record(any())
        assertFalse(sut.sendUiState.value.isRetainedHardwarePayment)
    }

    @Test
    fun `the amount input cap reaches only a retained amount for the same address`() = test {
        stubRetainedRecord()
        setSendState(nearMaxRetainedState())

        sut.refreshRetainedRetryAmount()
        assertEquals(RETAINED_AMOUNT_SATS, sut.sendUiState.value.retainedRetryAmountSats)

        setSendState(nearMaxRetainedState().copy(address = "bcrt1qother"))
        sut.refreshRetainedRetryAmount()
        assertNull(sut.sendUiState.value.retainedRetryAmountSats)
    }

    @Test
    fun `switching to the hardware wallet accepts the retained amount`() = test {
        stubRetainedRecord()
        hwWallets.value = persistentListOf(hardwareWallet(fundingBalanceSats = RETAINED_AMOUNT_SATS))
        whenever(hwWalletRepo.maxSpendableFunding(any(), any(), any()))
            .thenReturn(Result.success(RETAINED_AMOUNT_SATS - 500uL))
        whenever(hwWalletRepo.estimateFundingMiningFee(any(), any(), any(), any()))
            .thenReturn(Result.failure(AppError("insufficient funds")))
        balanceState.value = BalanceState(maxSendOnchainSats = 100_000uL)
        setSendState(
            SendUiState(address = REGTEST_ADDRESS, amount = RETAINED_AMOUNT_SATS, payMethod = SendMethod.ONCHAIN)
        )

        sut.setSendEvent(SendEvent.PaymentMethodSelect(SendFundingSource.Hardware(HARDWARE_WALLET_ID)))
        advanceUntilIdle()

        assertEquals(HARDWARE_WALLET_ID, sut.sendUiState.value.hardwareWalletId)
        assertTrue(sut.sendUiState.value.isAmountInputValid)
    }

    @Test
    fun `typing an address on a hardware send enables continue without composing the exact maximum`() = test {
        hwWallets.value = persistentListOf(hardwareWallet(fundingBalanceSats = 50_000uL))
        whenever { hwWalletRepo.maxSpendableFunding(any(), any(), any()) }
            .doSuspendableAnswer { CompletableDeferred<Result<ULong>>().await() }
        whenever { coreService.decode(REGTEST_ADDRESS) }
            .thenReturn(Scanner.OnChain(OnChainInvoice(REGTEST_ADDRESS, 0uL, null, null, null)))
        whenever(coreService.validateBitcoinAddress(REGTEST_ADDRESS)).thenReturn(
            ValidationResult(REGTEST_ADDRESS, NetworkType.REGTEST, AddressType.P2WPKH),
        )
        sut.showSheet(Sheet.Send(hardwareWalletId = HARDWARE_WALLET_ID))
        advanceUntilIdle()

        sut.setSendEvent(SendEvent.AddressChange(REGTEST_ADDRESS))
        advanceUntilIdle()

        assertTrue(sut.sendUiState.value.isAddressInputValid)
        verify(hwWalletRepo, never()).maxSpendableFunding(any(), any(), any())
    }

    @Test
    fun `continue on a hardware send opens amount before the exact maximum is composed`() = test {
        val finishExact = CompletableDeferred<Unit>()
        hwWallets.value = persistentListOf(hardwareWallet(fundingBalanceSats = 50_000uL))
        whenever { hwWalletRepo.maxSpendableFunding(any(), any(), any()) }
            .doSuspendableAnswer {
                finishExact.await()
                Result.success(48_000uL)
            }
        whenever { coreService.decode(REGTEST_ADDRESS) }
            .thenReturn(Scanner.OnChain(OnChainInvoice(REGTEST_ADDRESS, 0uL, null, null, null)))
        whenever(coreService.validateBitcoinAddress(REGTEST_ADDRESS)).thenReturn(
            ValidationResult(REGTEST_ADDRESS, NetworkType.REGTEST, AddressType.P2WPKH),
        )
        sut.setIsAuthenticated(true)
        sut.showSheet(Sheet.Send(hardwareWalletId = HARDWARE_WALLET_ID))
        advanceUntilIdle()

        sut.sendEffect.test {
            sut.setSendEvent(SendEvent.AddressContinue(REGTEST_ADDRESS))
            advanceUntilIdle()

            assertEquals(SendEffect.NavigateToAmount, awaitItem())
            assertEquals(REGTEST_ADDRESS, sut.sendUiState.value.addressInput)
            val estimate = sut.sendUiState.value.hardwareAvailableSats
            assertTrue(estimate in 1uL until 50_000uL)

            finishExact.complete(Unit)
            advanceUntilIdle()

            assertEquals(48_000uL, sut.sendUiState.value.hardwareAvailableSats)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `typing an address on a balance below the fee reserve checks the exact maximum before refusing`() = test {
        hwWallets.value = persistentListOf(hardwareWallet(fundingBalanceSats = 1_000uL))
        whenever(hwWalletRepo.maxSpendableFunding(any(), any(), any())).thenReturn(Result.success(800uL))
        whenever { coreService.decode(REGTEST_ADDRESS) }
            .thenReturn(Scanner.OnChain(OnChainInvoice(REGTEST_ADDRESS, 0uL, null, null, null)))
        whenever(coreService.validateBitcoinAddress(REGTEST_ADDRESS)).thenReturn(
            ValidationResult(REGTEST_ADDRESS, NetworkType.REGTEST, AddressType.P2WPKH),
        )
        sut.showSheet(Sheet.Send(hardwareWalletId = HARDWARE_WALLET_ID))
        advanceUntilIdle()
        clearInvocations(toastManager)

        sut.setSendEvent(SendEvent.AddressChange(REGTEST_ADDRESS))
        advanceUntilIdle()

        assertTrue(sut.sendUiState.value.isAddressInputValid)
        verify(toastManager, never()).enqueue(any())
    }

    @Test
    fun `typing an address with an amount above the estimate checks the exact maximum before refusing`() = test {
        hwWallets.value = persistentListOf(hardwareWallet(fundingBalanceSats = 50_000uL))
        whenever(hwWalletRepo.maxSpendableFunding(any(), any(), any())).thenReturn(Result.success(49_800uL))
        whenever { coreService.decode(REGTEST_ADDRESS) }
            .thenReturn(Scanner.OnChain(OnChainInvoice(REGTEST_ADDRESS, 49_700uL, null, null, null)))
        whenever(coreService.validateBitcoinAddress(REGTEST_ADDRESS)).thenReturn(
            ValidationResult(REGTEST_ADDRESS, NetworkType.REGTEST, AddressType.P2WPKH),
        )
        sut.showSheet(Sheet.Send(hardwareWalletId = HARDWARE_WALLET_ID))
        advanceUntilIdle()
        clearInvocations(toastManager)

        sut.setSendEvent(SendEvent.AddressChange(REGTEST_ADDRESS))
        advanceUntilIdle()

        assertTrue(sut.sendUiState.value.isAddressInputValid)
        verify(toastManager, never()).enqueue(any())
    }

    @Test
    fun `continue on a balance below the fee reserve opens amount with the exact maximum`() = test {
        hwWallets.value = persistentListOf(hardwareWallet(fundingBalanceSats = 1_000uL))
        whenever(hwWalletRepo.maxSpendableFunding(any(), any(), any())).thenReturn(Result.success(800uL))
        whenever { coreService.decode(REGTEST_ADDRESS) }
            .thenReturn(Scanner.OnChain(OnChainInvoice(REGTEST_ADDRESS, 0uL, null, null, null)))
        whenever(coreService.validateBitcoinAddress(REGTEST_ADDRESS)).thenReturn(
            ValidationResult(REGTEST_ADDRESS, NetworkType.REGTEST, AddressType.P2WPKH),
        )
        sut.setIsAuthenticated(true)
        sut.showSheet(Sheet.Send(hardwareWalletId = HARDWARE_WALLET_ID))
        advanceUntilIdle()

        sut.sendEffect.test {
            sut.setSendEvent(SendEvent.AddressContinue(REGTEST_ADDRESS))
            advanceUntilIdle()

            assertEquals(SendEffect.NavigateToAmount, awaitItem())
            assertEquals(800uL, sut.sendUiState.value.hardwareAvailableSats)
            verify(hwWalletRepo, times(1)).maxSpendableFunding(any(), any(), any())
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `continue again after leaving amount opens it while the exact maximum is still composing`() = test {
        hwWallets.value = persistentListOf(hardwareWallet(fundingBalanceSats = 50_000uL))
        whenever { hwWalletRepo.maxSpendableFunding(any(), any(), any()) }
            .doSuspendableAnswer { CompletableDeferred<Result<ULong>>().await() }
        whenever { coreService.decode(REGTEST_ADDRESS) }
            .thenReturn(Scanner.OnChain(OnChainInvoice(REGTEST_ADDRESS, 0uL, null, null, null)))
        whenever(coreService.validateBitcoinAddress(REGTEST_ADDRESS)).thenReturn(
            ValidationResult(REGTEST_ADDRESS, NetworkType.REGTEST, AddressType.P2WPKH),
        )
        sut.setIsAuthenticated(true)
        sut.showSheet(Sheet.Send(hardwareWalletId = HARDWARE_WALLET_ID))
        advanceUntilIdle()

        sut.sendEffect.test {
            sut.setSendEvent(SendEvent.AddressContinue(REGTEST_ADDRESS))
            advanceUntilIdle()
            assertEquals(SendEffect.NavigateToAmount, awaitItem())

            sut.setSendEvent(SendEvent.AddressContinue(REGTEST_ADDRESS))
            advanceUntilIdle()
            assertEquals(SendEffect.NavigateToAmount, awaitItem())
            cancelAndIgnoreRemainingEvents()
        }
    }

    private suspend fun openHardwareAmount(exact: CompletableDeferred<Result<ULong>>) {
        hwWallets.value = persistentListOf(hardwareWallet(fundingBalanceSats = 50_000uL))
        whenever { hwWalletRepo.maxSpendableFunding(eq(HARDWARE_WALLET_ID), any(), any()) }
            .doSuspendableAnswer { exact.await() }
        whenever { coreService.decode(REGTEST_ADDRESS) }
            .thenReturn(Scanner.OnChain(OnChainInvoice(REGTEST_ADDRESS, 0uL, null, null, null)))
        whenever(coreService.validateBitcoinAddress(REGTEST_ADDRESS)).thenReturn(
            ValidationResult(REGTEST_ADDRESS, NetworkType.REGTEST, AddressType.P2WPKH),
        )
        sut.setIsAuthenticated(true)
        sut.showSheet(Sheet.Send(hardwareWalletId = HARDWARE_WALLET_ID))
        sut.setSendEvent(SendEvent.AddressContinue(REGTEST_ADDRESS))
    }

    @Test
    fun `an amount picked with available follows the exact hardware maximum when it lands`() = test {
        val exact = CompletableDeferred<Result<ULong>>()
        openHardwareAmount(exact)
        advanceUntilIdle()
        val estimate = sut.sendUiState.value.hardwareAvailableSats

        sut.setSendEvent(SendEvent.AmountMax(estimate))
        advanceUntilIdle()
        exact.complete(Result.success(48_000uL))
        advanceUntilIdle()

        assertEquals(48_000uL, sut.sendUiState.value.amount)
        assertTrue(sut.sendUiState.value.isHardwareMax)
    }

    @Test
    fun `a typed amount equal to the hardware estimate stays when the exact maximum lands`() = test {
        val exact = CompletableDeferred<Result<ULong>>()
        openHardwareAmount(exact)
        advanceUntilIdle()
        val estimate = sut.sendUiState.value.hardwareAvailableSats

        sut.setSendEvent(SendEvent.AmountChange(estimate))
        advanceUntilIdle()
        exact.complete(Result.success(48_000uL))
        advanceUntilIdle()

        assertEquals(estimate, sut.sendUiState.value.amount)
        assertEquals(48_000uL, sut.sendUiState.value.hardwareAvailableSats)
    }

    @Test
    fun `continue on a hardware max waits for the exact maximum before quoting the fee`() = test {
        val exact = CompletableDeferred<Result<ULong>>()
        openHardwareAmount(exact)
        whenever(hwWalletRepo.estimateFundingMiningFee(any(), any(), any(), any())).thenReturn(Result.success(250uL))
        advanceUntilIdle()
        sut.setSendEvent(SendEvent.AmountMax(sut.sendUiState.value.hardwareAvailableSats))
        advanceUntilIdle()

        sut.setSendEvent(SendEvent.AmountContinue)
        advanceUntilIdle()
        verify(hwWalletRepo, never()).estimateFundingMiningFee(any(), any(), any(), any())
        assertTrue(sut.sendUiState.value.isLoading)

        exact.complete(Result.success(48_000uL))
        advanceUntilIdle()

        verify(hwWalletRepo).estimateFundingMiningFee(any(), any(), eq(48_000uL), any())
        assertEquals(48_000uL, sut.sendUiState.value.amount)
    }

    @Test
    fun `back while continue waits for the hardware maximum does not open confirm`() = test {
        val exact = CompletableDeferred<Result<ULong>>()
        openHardwareAmount(exact)
        whenever(hwWalletRepo.estimateFundingMiningFee(any(), any(), any(), any())).thenReturn(Result.success(250uL))
        advanceUntilIdle()
        sut.setSendEvent(SendEvent.AmountMax(sut.sendUiState.value.hardwareAvailableSats))
        advanceUntilIdle()

        sut.sendEffect.test {
            sut.setSendEvent(SendEvent.AmountContinue)
            advanceUntilIdle()
            sut.setSendEvent(SendEvent.AmountReset)
            exact.complete(Result.success(48_000uL))
            advanceUntilIdle()
            expectNoEvents()
        }
        verify(hwWalletRepo, never()).estimateFundingMiningFee(any(), any(), any(), any())
    }

    @Test
    fun `leaving amount while continue waits for the hardware maximum does not open confirm`() = test {
        val exact = CompletableDeferred<Result<ULong>>()
        openHardwareAmount(exact)
        whenever(hwWalletRepo.estimateFundingMiningFee(any(), any(), any(), any())).thenReturn(Result.success(250uL))
        advanceUntilIdle()
        sut.setSendEvent(SendEvent.AmountMax(sut.sendUiState.value.hardwareAvailableSats))
        advanceUntilIdle()

        sut.sendEffect.test {
            sut.setSendEvent(SendEvent.AmountContinue)
            advanceUntilIdle()
            sut.onAmountLeft()
            exact.complete(Result.success(48_000uL))
            advanceUntilIdle()
            expectNoEvents()
        }
        verify(hwWalletRepo, never()).estimateFundingMiningFee(any(), any(), any(), any())
    }

    @Test
    fun `closing send while continue waits for the hardware maximum does not open confirm`() = test {
        val exact = CompletableDeferred<Result<ULong>>()
        openHardwareAmount(exact)
        whenever(hwWalletRepo.estimateFundingMiningFee(any(), any(), any(), any())).thenReturn(Result.success(250uL))
        advanceUntilIdle()
        sut.setSendEvent(SendEvent.AmountMax(sut.sendUiState.value.hardwareAvailableSats))
        advanceUntilIdle()

        sut.sendEffect.test {
            sut.setSendEvent(SendEvent.AmountContinue)
            advanceUntilIdle()
            sut.hideSheet()
            exact.complete(Result.success(48_000uL))
            advanceUntilIdle()
            expectNoEvents()
        }
        verify(hwWalletRepo, never()).estimateFundingMiningFee(any(), any(), any(), any())
    }

    @Test
    fun `switching hardware wallets after max keeps the amount`() = test {
        val exact = CompletableDeferred<Result<ULong>>()
        openHardwareAmount(exact)
        hwWallets.value = persistentListOf(
            hardwareWallet(fundingBalanceSats = 50_000uL),
            hardwareWallet(fundingBalanceSats = 100_000uL, id = OTHER_HARDWARE_WALLET_ID),
        )
        whenever(hwWalletRepo.maxSpendableFunding(eq(OTHER_HARDWARE_WALLET_ID), any(), any()))
            .thenReturn(Result.success(98_000uL))
        exact.complete(Result.success(48_000uL))
        advanceUntilIdle()
        sut.setSendEvent(SendEvent.AmountMax(48_000uL))
        advanceUntilIdle()

        sut.setSendEvent(SendEvent.PaymentMethodSelect(SendFundingSource.Hardware(OTHER_HARDWARE_WALLET_ID)))
        advanceUntilIdle()

        assertEquals(OTHER_HARDWARE_WALLET_ID, sut.sendUiState.value.hardwareWalletId)
        assertEquals(98_000uL, sut.sendUiState.value.hardwareAvailableSats)
        assertEquals(48_000uL, sut.sendUiState.value.amount)
        assertFalse(sut.sendUiState.value.isHardwareMax)
    }

    @Test
    fun `switching to savings after a hardware max does not wait for the hardware maximum`() = test {
        val exact = CompletableDeferred<Result<ULong>>()
        openHardwareAmount(exact)
        advanceUntilIdle()
        sut.setSendEvent(SendEvent.AmountMax(sut.sendUiState.value.hardwareAvailableSats))
        advanceUntilIdle()

        sut.setSendEvent(SendEvent.PaymentMethodSelect(SendFundingSource.Savings))
        advanceUntilIdle()
        assertNull(sut.sendUiState.value.hardwareWalletId)
        assertFalse(sut.sendUiState.value.isHardwareMax)

        sut.setSendEvent(SendEvent.AmountContinue)
        advanceUntilIdle()
        assertFalse(sut.sendUiState.value.isLoading)
        exact.complete(Result.success(48_000uL))
    }

    @Test
    fun `a hardware maximum composed for an earlier speed is dropped`() = test {
        val exact = CompletableDeferred<Result<ULong>>()
        openHardwareAmount(exact)
        advanceUntilIdle()
        sut.setSendEvent(SendEvent.AmountMax(sut.sendUiState.value.hardwareAvailableSats))
        advanceUntilIdle()
        // Only the first compose stays pending; the speed change composes its own maximum.
        whenever(hwWalletRepo.maxSpendableFunding(eq(HARDWARE_WALLET_ID), any(), any()))
            .thenReturn(Result.success(45_000uL))

        sut.setTransactionSpeed(TransactionSpeed.Custom(50u))
        advanceUntilIdle()
        exact.complete(Result.success(48_000uL))
        advanceUntilIdle()

        assertEquals(TransactionSpeed.Custom(50u), sut.sendUiState.value.speed)
        assertEquals(45_000uL, sut.sendUiState.value.hardwareAvailableSats)
        assertEquals(45_000uL, sut.sendUiState.value.amount)
    }

    @Test
    fun `scanning a near-max amount passes the balance gate only for the retained payment`() = test {
        stubRetainedRecord()
        whenever(hwWalletRepo.maxSpendableFunding(any(), any(), any()))
            .thenReturn(Result.success(RETAINED_AMOUNT_SATS - 500uL))
        whenever(hwWalletRepo.estimateFundingMiningFee(any(), any(), any(), any())).thenReturn(Result.success(250uL))
        whenever(coreService.decode(any())).thenAnswer {
            val sats = it.getArgument<String>(0).substringAfter("sats=").toULong()
            Scanner.OnChain(OnChainInvoice(REGTEST_ADDRESS, sats, null, null, null))
        }
        whenever(coreService.validateBitcoinAddress(REGTEST_ADDRESS)).thenReturn(
            ValidationResult(REGTEST_ADDRESS, NetworkType.REGTEST, AddressType.P2WPKH),
        )
        whenever(formatMoneyValue(any())).thenReturn("499 sats")
        sut.setIsAuthenticated(true)
        sut.showSheet(Sheet.Send(hardwareWalletId = HARDWARE_WALLET_ID))
        advanceUntilIdle()
        clearInvocations(toastManager)

        sut.onScanResult("bitcoin:$REGTEST_ADDRESS?sats=${RETAINED_AMOUNT_SATS - 1uL}")
        advanceUntilIdle()

        verify(toastManager).enqueue(check { assertEquals("InsufficientSavingsToast", it.testTag) })
        clearInvocations(toastManager)

        sut.onScanResult("bitcoin:$REGTEST_ADDRESS?sats=$RETAINED_AMOUNT_SATS")
        advanceUntilIdle()

        verify(toastManager, never()).enqueue(any())
        assertEquals(RETAINED_AMOUNT_SATS, sut.sendUiState.value.amount)
    }

    @Test
    fun `a home scan of a near-max retained payment picks its wallet and retries at the original fee`() = test {
        val input = stubHomeNearMaxRetainedScan(scanSats = NEAR_MAX_RETAINED.amountSats)

        sut.showScannerSheet()
        sut.onScannerSheetResult(input)
        advanceUntilIdle()

        assertEquals(Sheet.Send(SendRoute.Confirm), sut.currentSheet.value)
        val state = sut.sendUiState.value
        assertEquals(HARDWARE_WALLET_ID, state.hardwareWalletId)
        assertEquals(NEAR_MAX_RETAINED.amountSats, state.amount)
        assertTrue(state.isRetainedHardwarePayment)
        assertEquals(TransactionSpeed.Custom(NEAR_MAX_RETAINED.feeRate.toUInt()), state.speed)
        assertEquals(OnchainFeeUi(FeeRate.CUSTOM, NEAR_MAX_RETAINED.miningFeeSats.toLong()), state.onchainFeeUi)
        verify(toastManager, never()).enqueue(any())
    }

    @Test
    fun `a home scan of a new near-max payment is still held to today's fee`() = test {
        val cases = listOf(
            NEAR_MAX_RETAINED.amountSats - 1uL to NEAR_MAX_RETAINED,
            NEAR_MAX_RETAINED.amountSats to NEAR_MAX_RETAINED.copy(observed = true),
            NEAR_MAX_RETAINED.amountSats to NEAR_MAX_RETAINED.copy(retryWasRefused = true),
        )
        for ((scanSats, record) in cases) {
            sut.hideSheet()
            advanceUntilIdle()
            clearInvocations(toastManager)
            val input = stubHomeNearMaxRetainedScan(scanSats = scanSats, record = record)

            sut.showScannerSheet()
            sut.onScannerSheetResult(input)
            advanceUntilIdle()

            assertFalse(sut.currentSheet.value is Sheet.Send)
            assertFalse(sut.sendUiState.value.isRetainedHardwarePayment)
            val toasts = argumentCaptor<Toast>()
            verify(toastManager, atLeast(1)).enqueue(toasts.capture())
            assertTrue(toasts.allValues.any { it.testTag == "InsufficientSavingsToast" })
        }
    }

    /** The retained send spent the whole wallet at 1 sat/vB; today's Fast rate is 3 sat/vB. */
    private suspend fun stubHomeNearMaxRetainedScan(
        scanSats: ULong,
        record: HwRetainedSend = NEAR_MAX_RETAINED,
    ): String {
        val input = stubOnchainAmountScan(amountSats = scanSats)
        val onchainInfo = mock<IBtInfoOnchain>()
        val btInfo = mock<IBtInfo>()
        whenever(onchainInfo.feeRates).thenReturn(FeeRates(fast = 3u, mid = 2u, slow = 1u))
        whenever(btInfo.onchain).thenReturn(onchainInfo)
        whenever(blocktankRepo.blocktankState).thenReturn(MutableStateFlow(BlocktankState(info = btInfo)))
        settingsData.value = SettingsData(defaultTransactionSpeed = TransactionSpeed.Fast)
        balanceState.value = BalanceState(maxSendOnchainSats = 0u)
        hwWallets.value = persistentListOf(hardwareWallet(fundingBalanceSats = record.totalSpent))
        whenever(hwWalletRepo.maxSpendableFunding(any(), any(), any()))
            .thenReturn(Result.success(record.totalSpent - 1_350uL))
        whenever(hwWalletRepo.estimateFundingMiningFee(any(), any(), any(), any()))
            .thenReturn(Result.failure(Exception("insufficient funds for amount and fee")))
        whenever(hwRetainedSendRepo.record(any())).thenReturn(Result.success(record))
        return input
    }

    @Test
    fun `going back to amount releases the ordinary fee lock and the review locks it again`() = test {
        stubRetainedRecord()
        settingsData.value = SettingsData(coinSelectAuto = false, defaultTransactionSpeed = TransactionSpeed.Fast)
        hwWallets.value = persistentListOf(hardwareWallet(fundingBalanceSats = RETAINED_AMOUNT_SATS))
        setSendState(nearMaxRetainedState())
        sut.setSendEvent(SendEvent.AmountContinue)
        advanceUntilIdle()
        assertTrue(sut.sendUiState.value.isRetainedHardwarePayment)
        assertFalse(sut.sendUiState.value.canSwitchFundingSource)

        sut.releaseRetainedFeeLock()

        val released = sut.sendUiState.value
        assertFalse(released.isRetainedHardwarePayment)
        assertEquals(TransactionSpeed.Fast, released.speed)
        assertEquals(OnchainFeeUi(FeeRate.fromSpeed(TransactionSpeed.Fast)), released.onchainFeeUi)
        assertTrue(released.isAmountInputValid)
        assertTrue(released.canSwitchFundingSource)

        sut.setSendEvent(SendEvent.AmountContinue)
        advanceUntilIdle()

        val relocked = sut.sendUiState.value
        assertTrue(relocked.isRetainedHardwarePayment)
        assertEquals(TransactionSpeed.Custom(RETAINED_RETRY.feeRate.toUInt()), relocked.speed)
    }

    @Test
    fun `an edited payment is estimated at the default speed instead of the locked rate`() = test {
        stubRetainedRecord()
        settingsData.value = SettingsData(coinSelectAuto = false, defaultTransactionSpeed = TransactionSpeed.Slow)
        val feeRates = FeeRates(fast = 30u, mid = 20u, slow = 10u)
        whenever(hwWalletRepo.estimateFundingMiningFee(any(), any(), any(), any())).thenReturn(Result.success(111uL))
        val changes = listOf<(SendUiState) -> SendUiState>(
            { it.copy(amount = RETAINED_AMOUNT_SATS - 1uL) },
            { it.copy(address = "bcrt1qother") },
        )
        for (change in changes) {
            clearInvocations(hwWalletRepo)
            setSendState(nearMaxRetainedState().copy(feeRates = feeRates, hardwareAvailableSats = 100_000uL))
            sut.setSendEvent(SendEvent.AmountContinue)
            advanceUntilIdle()
            assertTrue(sut.sendUiState.value.isRetainedHardwarePayment)

            setSendState(change(sut.sendUiState.value))
            sut.setSendEvent(SendEvent.AmountContinue)
            advanceUntilIdle()

            assertFalse(sut.sendUiState.value.isRetainedHardwarePayment)
            assertEquals(TransactionSpeed.Slow, sut.sendUiState.value.speed)
            verify(hwWalletRepo, atLeast(1)).estimateFundingMiningFee(any(), any(), any(), eq(10uL))
            verify(hwWalletRepo, never()).estimateFundingMiningFee(any(), any(), any(), eq(RETAINED_RETRY.feeRate))
        }
    }

    @Test
    fun `a blocking answer clears the fee lock before the warning so yes send signs the shown fee`() = test {
        stubRetainedReviewFiatValue()
        settingsData.value = SettingsData(coinSelectAuto = false, defaultTransactionSpeed = TransactionSpeed.Fast)
        setSendState(retainedReviewState())
        applyRetainedStatus(RETAINED_RETRY)
        assertTrue(sut.sendUiState.value.isRetainedHardwarePayment)
        assertFalse(sut.sendUiState.value.needsRetainedSendWarning)

        // The watcher marked the record while the review was open: the next read answers Blocking.
        applyRetainedStatus(HwRetainedSendStatus.Blocking)

        assertFalse(sut.sendUiState.value.isRetainedHardwarePayment)
        assertEquals(TransactionSpeed.Fast, sut.sendUiState.value.speed)
        assertTrue(sut.sendUiState.value.needsRetainedSendWarning)
    }

    @Test
    fun `a stale retained lock is revalidated when the record has gone`() = test {
        stubRetainedRecord()
        settingsData.value = SettingsData(coinSelectAuto = false)
        setSendState(nearMaxRetainedState())
        sut.setSendEvent(SendEvent.AmountContinue)
        advanceUntilIdle()
        assertTrue(sut.sendUiState.value.isAmountInputValid)

        whenever(hwRetainedSendRepo.record(any())).thenReturn(Result.success(null))
        applyRetainedStatus(HwRetainedSendStatus.None)
        advanceUntilIdle()

        assertFalse(sut.sendUiState.value.isRetainedHardwarePayment)
        assertFalse(sut.sendUiState.value.isAmountInputValid)
    }

    @Test
    fun `a retry status locks the original fee and the fee cannot be edited`() = test {
        setSendState(retainedReviewState())
        applyRetainedStatus(RETAINED_RETRY)

        val locked = sut.sendUiState.value
        assertTrue(locked.isRetainedHardwarePayment)
        assertEquals(TransactionSpeed.Custom(RETAINED_RETRY.feeRate.toUInt()), locked.speed)
        assertEquals(OnchainFeeUi(FeeRate.CUSTOM, RETAINED_RETRY.miningFeeSats.toLong()), locked.onchainFeeUi)
        sut.sendEffect.test {
            sut.setSendEvent(SendEvent.SpeedAndFee)
            sut.onSelectSpeed(TransactionSpeed.Custom(0u))
            sut.onSelectSpeed(TransactionSpeed.Fast)
            sut.setTransactionSpeed(TransactionSpeed.Fast)
            advanceUntilIdle()

            assertEquals(locked, sut.sendUiState.value)
            expectNoEvents()
        }
    }

    @Test
    fun `moving to another amount or address releases the fee lock`() = test {
        settingsData.value = SettingsData(coinSelectAuto = false, defaultTransactionSpeed = TransactionSpeed.Fast)
        val changes = listOf<(SendUiState) -> SendUiState>(
            { it.copy(amount = 2_000uL) },
            { it.copy(address = "bcrt1qother") },
        )
        for (change in changes) {
            setSendState(retainedReviewState())
            applyRetainedStatus(RETAINED_RETRY)
            assertTrue(sut.sendUiState.value.isRetainedHardwarePayment)

            setSendState(change(sut.sendUiState.value))
            applyRetainedStatus(HwRetainedSendStatus.Blocking)
            advanceUntilIdle()

            assertFalse(sut.sendUiState.value.isRetainedHardwarePayment)
            assertEquals(TransactionSpeed.Fast, sut.sendUiState.value.speed)
            assertEquals(FeeRate.fromSpeed(TransactionSpeed.Fast), sut.sendUiState.value.onchainFeeUi.rate)
        }
    }

    @Test
    fun `retained status reads settings only when a fee lock is released`() = test {
        setSendState(retainedReviewState())
        clearInvocations(settingsStore)

        applyRetainedStatus(HwRetainedSendStatus.None)
        applyRetainedStatus(RETAINED_RETRY)

        verify(settingsStore, never()).data

        applyRetainedStatus(HwRetainedSendStatus.None)

        verify(settingsStore, atLeast(1)).data
    }

    @Test
    fun `swipe and confirm pay nothing while the retained record check is pending`() = test {
        stubRetainedReviewFiatValue()
        setSendState(retainedReviewState())
        assertTrue(sut.sendUiState.value.isRetainedSendCheckPending)
        assertFalse(sut.sendUiState.value.isHardwareReviewReady)

        sut.sendEffect.test {
            swipeToPay()
            advanceUntilIdle()
            assertFalse(sut.sendUiState.value.shouldConfirmPay)
            assertNull(sut.sendUiState.value.showSanityWarningDialog)
            assertEquals(SendEffect.ReviewAgain, awaitItem())

            setSendState(sut.sendUiState.value.copy(shouldConfirmPay = true))
            sut.setSendEvent(SendEvent.PayConfirmed)
            advanceUntilIdle()
            expectNoEvents()

            setSendState(sut.sendUiState.value.copy(shouldConfirmPay = false))
            applyRetainedStatus(HwRetainedSendStatus.None)
            assertTrue(sut.sendUiState.value.isHardwareReviewReady)

            swipeToPay()
            advanceUntilIdle()
            assertTrue(sut.sendUiState.value.shouldConfirmPay)
            sut.setSendEvent(SendEvent.PayConfirmed)
            assertEquals(SendEffect.NavigateToHardwareSign(sut.sendUiState.value.session), awaitItem())
        }
    }

    private fun retainedReviewState() = SendUiState(
        address = REGTEST_ADDRESS,
        amount = 1_000uL,
        isAmountInputValid = true,
        hardwareWalletId = HARDWARE_WALLET_ID,
        hardwareAvailableSats = 100_000uL,
        payMethod = SendMethod.ONCHAIN,
        onchainFeeUi = OnchainFeeUi(sats = 100L),
    )

    private fun nearMaxRetainedState() = retainedReviewState().copy(
        amount = RETAINED_AMOUNT_SATS,
        isAmountInputValid = false,
        hardwareAvailableSats = RETAINED_AMOUNT_SATS - 500uL,
        speed = TransactionSpeed.Fast,
    )

    private suspend fun stubRetainedRecord(retryWasRefused: Boolean = false, observed: Boolean = false) {
        whenever(hwRetainedSendRepo.record(any())).thenReturn(
            Result.success(
                HwRetainedSend(
                    walletId = HARDWARE_WALLET_ID,
                    address = REGTEST_ADDRESS,
                    amountSats = RETAINED_AMOUNT_SATS,
                    serializedTx = "00",
                    miningFeeSats = RETAINED_RETRY.miningFeeSats,
                    feeRate = RETAINED_RETRY.feeRate,
                    totalSpent = RETAINED_AMOUNT_SATS + RETAINED_RETRY.miningFeeSats,
                    retryWasRefused = retryWasRefused,
                    observed = observed,
                )
            )
        )
    }

    private suspend fun applyRetainedStatus(status: HwRetainedSendStatus) {
        val state = sut.sendUiState.value
        sut.applyRetainedSendStatus(requireNotNull(state.hardwareWalletId), state.address, state.amount, status)
    }

    private fun stubRetainedReviewFiatValue() {
        settingsData.value = SettingsData(coinSelectAuto = false)
        whenever(currencyRepo.convertSatsToFiat(any(), anyOrNull())).thenReturn(
            Result.success(
                ConvertedAmount(
                    value = BigDecimal.ZERO,
                    formatted = "0.00",
                    symbol = "$",
                    currency = USD,
                    flag = "",
                    sats = 1_000,
                )
            )
        )
    }

    @Test
    fun `fixed lightning invoice opens confirmation before its routing fee returns`() = test {
        val bolt11 = "lnbcrt1fixedamount"
        val estimateStarted = CompletableDeferred<Unit>()
        val feeEstimate = CompletableDeferred<Result<ULong>>()
        stubLightningScan(bolt11 = bolt11, amountSats = 1_000uL)
        whenever(lightningRepo.estimateRoutingFees(bolt11)).doSuspendableAnswer {
            estimateStarted.complete(Unit)
            feeEstimate.await()
        }
        sut.setIsAuthenticated(true)

        sut.onScanResult(bolt11)
        estimateStarted.await()
        advanceUntilIdle()
        val pendingSheet = sut.currentSheet.value
        val pendingState = sut.sendUiState.value
        feeEstimate.complete(Result.success(2uL))
        advanceUntilIdle()

        assertEquals(Sheet.Send(SendRoute.Confirm), pendingSheet)
        assertTrue(pendingState.isAmountInputValid)
        assertEquals(1_000uL, pendingState.amount)
        assertNull(pendingState.lightningFeeSats)
        assertEquals(Sheet.Send(SendRoute.Confirm), sut.currentSheet.value)
        assertEquals(2L, sut.sendUiState.value.lightningFeeSats)
    }

    @Test
    fun `fixed lightning invoice remains reviewable when routing fee estimation fails`() = test {
        val bolt11 = "lnbcrt1unavailablefee"
        stubLightningScan(bolt11 = bolt11, amountSats = 1_000uL)
        sut.setIsAuthenticated(true)

        sut.onScanResult(bolt11)
        advanceUntilIdle()

        assertEquals(Sheet.Send(SendRoute.Confirm), sut.currentSheet.value)
        assertEquals(1_000uL, sut.sendUiState.value.amount)
        assertNull(sut.sendUiState.value.lightningFeeSats)
    }

    @Test
    fun `new scan replaces an invoice with pending routing fee estimation`() = test {
        val firstInvoice = "lnbcrt1pendingfee"
        val latestInvoice = "lnbcrt1latestfee"
        val estimateStarted = CompletableDeferred<Unit>()
        stubLightningScan(bolt11 = firstInvoice, amountSats = 1_000uL)
        stubLightningScan(bolt11 = latestInvoice, amountSats = 2_000uL)
        whenever(lightningRepo.estimateRoutingFees(firstInvoice)).doSuspendableAnswer {
            estimateStarted.complete(Unit)
            awaitCancellation()
        }
        whenever(lightningRepo.estimateRoutingFees(latestInvoice)).thenReturn(Result.success(3uL))
        sut.setIsAuthenticated(true)

        sut.onScanResult(firstInvoice)
        estimateStarted.await()
        advanceUntilIdle()
        assertEquals(Sheet.Send(SendRoute.Confirm), sut.currentSheet.value)
        sut.onScanResult(latestInvoice)
        advanceUntilIdle()

        assertEquals(Sheet.Send(SendRoute.Confirm), sut.currentSheet.value)
        assertEquals(latestInvoice, sut.sendUiState.value.decodedInvoice?.bolt11)
        assertEquals(2_000uL, sut.sendUiState.value.amount)
        assertEquals(3L, sut.sendUiState.value.lightningFeeSats)
    }

    @Test
    fun `reset send flow ignores a pending invoice routing fee and confirmation`() = test {
        val bolt11 = "lnbcrt1pendingfee"
        val estimateStarted = CompletableDeferred<Unit>()
        val feeEstimate = CompletableDeferred<Result<ULong>>()
        stubLightningScan(bolt11 = bolt11, amountSats = 1_000uL)
        whenever(lightningRepo.estimateRoutingFees(bolt11)).doSuspendableAnswer {
            estimateStarted.complete(Unit)
            feeEstimate.await()
        }
        sut.setIsAuthenticated(true)

        sut.onScanResult(bolt11)
        estimateStarted.await()
        val newSheet = Sheet.Send(SendRoute.Recipient)
        sut.showSheet(newSheet)
        sut.resetSendState()
        advanceUntilIdle()
        val newState = sut.sendUiState.value

        feeEstimate.complete(Result.success(2uL))
        advanceUntilIdle()

        assertEquals(newState, sut.sendUiState.value)
        assertEquals(newSheet, sut.currentSheet.value)
    }

    @Test
    fun `fixed LNURL payment has valid amount`() = test {
        val lnurl = "lnurl1fixedamount"
        whenever { coreService.decode(lnurl) }.thenReturn(
            Scanner.LnurlPay(
                LnurlPayData(
                    uri = lnurl,
                    callback = "https://example.com/callback",
                    minSendable = 1_000_000uL,
                    maxSendable = 1_000_000uL,
                    metadataStr = "[]",
                    commentAllowed = null,
                    allowsNostr = false,
                    nostrPubkey = null,
                )
            )
        )
        whenever(lightningRepo.canSend(1_000uL)).thenReturn(true)

        sut.onScanResult(lnurl)
        advanceUntilIdle()

        assertTrue(sut.sendUiState.value.isAmountInputValid)
    }

    @Test
    fun `hardware send rejects scanned non-onchain payment requests`() = test {
        val scans = nonOnchainPaymentScans()
        whenever(context.getString(R.string.hardware__send_onchain_only_title)).thenReturn("On-chain only")
        scans.forEach { (input, scan) ->
            whenever { coreService.decode(input) }.thenReturn(scan)
        }
        sut.showSheet(Sheet.Send(hardwareWalletId = HARDWARE_WALLET_ID))
        advanceUntilIdle()
        clearInvocations(toastManager)

        scans.forEach { (input, _) ->
            sut.onScanResult(input)
            advanceUntilIdle()

            assertEquals(HARDWARE_WALLET_ID, sut.sendUiState.value.hardwareWalletId)
            assertEquals(SendMethod.ONCHAIN, sut.sendUiState.value.payMethod)
        }
        verify(toastManager, times(scans.size)).enqueue(check { assertEquals("On-chain only", it.title) })
    }

    @Test
    fun `hardware send refuses an lnurl without an address before decoding it`() = test {
        whenever(context.getString(R.string.hardware__send_onchain_only_title)).thenReturn("On-chain only")
        sut.showSheet(Sheet.Send(hardwareWalletId = HARDWARE_WALLET_ID))
        advanceUntilIdle()
        clearInvocations(toastManager, coreService)
        val inputs = listOf(
            "bitcoin:?lightning=lnurl1dp68gurn8ghj7",
            "BITCOIN:?AMOUNT=0.00002&LIGHTNING=LNURL1DP68GURN8GHJ7",
        )

        inputs.forEach { input ->
            sut.onScanResult(input)
            advanceUntilIdle()
            sut.setSendEvent(SendEvent.AddressChange(input))
            advanceUntilIdle()

            assertFalse(sut.sendUiState.value.isAddressInputValid)
            assertEquals(HARDWARE_WALLET_ID, sut.sendUiState.value.hardwareWalletId)
        }

        verify(coreService, never()).decode(any())
        verify(toastManager, times(inputs.size * 2)).enqueue(check { assertEquals("On-chain only", it.title) })
    }

    @Test
    fun `hardware send rejects pasted non-onchain payment requests`() = test {
        val scans = nonOnchainPaymentScans()
        whenever(context.getString(R.string.hardware__send_onchain_only_title)).thenReturn("On-chain only")
        scans.forEach { (input, scan) ->
            whenever { coreService.decode(input) }.thenReturn(scan)
        }
        sut.showSheet(Sheet.Send(hardwareWalletId = HARDWARE_WALLET_ID))
        advanceUntilIdle()
        clearInvocations(toastManager)

        scans.forEach { (input, _) ->
            val clipData = mock<ClipData>()
            val item = mock<ClipData.Item>()
            whenever(item.text).thenReturn(input)
            whenever(clipData.getItemAt(0)).thenReturn(item)
            whenever(clipboardManager.primaryClip).thenReturn(clipData)

            sut.setSendEvent(SendEvent.Paste)
            advanceUntilIdle()

            assertEquals(HARDWARE_WALLET_ID, sut.sendUiState.value.hardwareWalletId)
            assertEquals(SendMethod.ONCHAIN, sut.sendUiState.value.payMethod)
        }
        verify(toastManager, times(scans.size)).enqueue(check { assertEquals("On-chain only", it.title) })
    }

    @Test
    fun `send collector accepts fresh amount continue after wallet recovery refusal`() = test {
        assertSendCollectorSurvivesRecovery(
            marker = Keychain.Key.PAYKIT_PENDING_BACKUP_RESTORE,
            event = SendEvent.AmountContinue,
            unreadable = false,
        )
    }

    @Test
    fun `send collector accepts fresh amount continue after USDT recovery refusal`() = test {
        assertSendCollectorSurvivesRecovery(
            marker = Keychain.Key.USDT_PENDING_BACKUP_RESTORE,
            event = SendEvent.AmountContinue,
            unreadable = false,
        )
    }

    @Test
    fun `send collector accepts fresh amount continue after unreadable wallet recovery refusal`() = test {
        assertSendCollectorSurvivesRecovery(
            marker = Keychain.Key.PAYKIT_PENDING_BACKUP_RESTORE,
            event = SendEvent.AmountContinue,
            unreadable = true,
        )
    }

    @Test
    fun `send collector accepts fresh amount continue after unreadable USDT recovery refusal`() = test {
        assertSendCollectorSurvivesRecovery(
            marker = Keychain.Key.USDT_PENDING_BACKUP_RESTORE,
            event = SendEvent.AmountContinue,
            unreadable = true,
        )
    }

    @Test
    fun `send collector accepts fresh coin selection continue after wallet recovery refusal`() = test {
        assertSendCollectorSurvivesRecovery(
            marker = Keychain.Key.PAYKIT_PENDING_BACKUP_RESTORE,
            event = SendEvent.CoinSelectionContinue(listOf(mock())),
            unreadable = false,
        )
    }

    @Test
    fun `send collector accepts fresh coin selection continue after USDT recovery refusal`() = test {
        assertSendCollectorSurvivesRecovery(
            marker = Keychain.Key.USDT_PENDING_BACKUP_RESTORE,
            event = SendEvent.CoinSelectionContinue(listOf(mock())),
            unreadable = false,
        )
    }

    @Test
    fun `send collector accepts fresh coin selection continue after unreadable wallet recovery refusal`() = test {
        assertSendCollectorSurvivesRecovery(
            marker = Keychain.Key.PAYKIT_PENDING_BACKUP_RESTORE,
            event = SendEvent.CoinSelectionContinue(listOf(mock())),
            unreadable = true,
        )
    }

    @Test
    fun `send collector accepts fresh coin selection continue after unreadable USDT recovery refusal`() = test {
        assertSendCollectorSurvivesRecovery(
            marker = Keychain.Key.USDT_PENDING_BACKUP_RESTORE,
            event = SendEvent.CoinSelectionContinue(listOf(mock())),
            unreadable = true,
        )
    }

    @Test
    fun `send collector handles amount fee wallet replacement without late confirmation`() = test {
        assertSendCollectorHandlesSuspendedFee(
            coinSelection = false,
            cancelScope = false,
        )
    }

    @Test
    fun `send collector handles amount fee scope cancellation without late confirmation`() = test {
        assertSendCollectorHandlesSuspendedFee(
            coinSelection = false,
            cancelScope = true,
        )
    }

    @Test
    fun `send collector handles coin selection fee wallet replacement without late confirmation`() = test {
        assertSendCollectorHandlesSuspendedFee(
            coinSelection = true,
            cancelScope = false,
        )
    }

    @Test
    fun `send collector handles coin selection fee scope cancellation without late confirmation`() = test {
        assertSendCollectorHandlesSuspendedFee(
            coinSelection = true,
            cancelScope = true,
        )
    }

    private suspend fun TestScope.assertSendCollectorSurvivesRecovery(
        marker: Keychain.Key,
        event: SendEvent,
        unreadable: Boolean,
    ) {
        val coinSelection = event is SendEvent.CoinSelectionContinue
        settingsData.value = SettingsData(coinSelectAuto = !coinSelection)
        balanceState.value = BalanceState(maxSendOnchainSats = 100_000u)
        val sheet = Sheet.Send(if (coinSelection) SendRoute.CoinSelection else SendRoute.Amount)
        sut.showSheet(sheet)
        runCurrent()
        setSendState(
            SendUiState(address = REGTEST_ADDRESS, amount = 1_000u, isAmountInputValid = true),
        )
        var blocked = true
        whenever(keychain.exists(marker.name)).thenAnswer {
            if (blocked && unreadable) throw AppError("Keychain unavailable")
            blocked
        }
        clearInvocations(lightningRepo, toastManager)

        sut.sendEffect.test {
            sut.setSendEvent(event)
            advanceUntilIdle()

            expectNoEvents()
            assertEquals(sheet, sut.currentSheet.value)
            assertFalse(sut.sendUiState.value.isLoading)
            assertFalse(sut.sendUiState.value.shouldConfirmPay)
            verify(lightningRepo, never()).calculateTotalFee(any(), anyOrNull(), any(), anyOrNull(), anyOrNull(), any())
            assertNoNativeSend()

            blocked = false
            advanceUntilIdle()
            expectNoEvents()
            verify(lightningRepo, never()).calculateTotalFee(any(), anyOrNull(), any(), anyOrNull(), anyOrNull(), any())

            sut.setSendEvent(SendEvent.AmountChange(2_000u))
            advanceUntilIdle()
            assertEquals(2_000uL, sut.sendUiState.value.amount)
            sut.setSendEvent(event)
            advanceUntilIdle()
            assertEquals(SendEffect.NavigateToConfirm, awaitItem())
            assertFalse(sut.sendUiState.value.isLoading)
            assertFalse(sut.sendUiState.value.shouldConfirmPay)
            expectNoEvents()
        }
        assertNoNativeSend()
        verify(toastManager, never()).enqueue(any())
    }

    private suspend fun TestScope.assertSendCollectorHandlesSuspendedFee(
        coinSelection: Boolean,
        cancelScope: Boolean,
    ) {
        settingsData.value = SettingsData(coinSelectAuto = !coinSelection)
        balanceState.value = BalanceState(maxSendOnchainSats = 100_000u, maxSendLightningSats = 100_000u)
        val sheet = Sheet.Send(if (coinSelection) SendRoute.CoinSelection else SendRoute.Amount)
        sut.showSheet(sheet)
        runCurrent()
        val bolt11 = "lnbcrt1pendingcontinue"
        setSendState(
            SendUiState(
                address = REGTEST_ADDRESS,
                amount = 1_000u,
                isAmountInputValid = true,
                payMethod = if (coinSelection) SendMethod.ONCHAIN else SendMethod.LIGHTNING,
                decodedInvoice = if (coinSelection) null else lightningInvoice(bolt11, 0u),
            ),
        )
        val estimateStarted = CompletableDeferred<Unit>()
        val feeEstimate = CompletableDeferred<Result<ULong>>()
        var estimateCancelled = false
        val estimate: suspend () -> Result<ULong> = {
            estimateStarted.complete(Unit)
            try {
                feeEstimate.await()
            } catch (cancelled: CancellationException) {
                estimateCancelled = true
                throw cancelled
            }
        }
        if (coinSelection) {
            whenever(lightningRepo.calculateTotalFee(any(), anyOrNull(), any(), anyOrNull(), anyOrNull(), any()))
                .doSuspendableAnswer { estimate() }
        } else {
            whenever(lightningRepo.estimateRoutingFeesForAmount(any(), any())).doSuspendableAnswer { estimate() }
        }
        val event = if (coinSelection) SendEvent.CoinSelectionContinue(listOf(mock())) else SendEvent.AmountContinue

        sut.sendEffect.test {
            sut.setSendEvent(event)
            runCurrent()
            assertTrue(estimateStarted.isCompleted)
            if (!coinSelection) assertTrue(sut.sendUiState.value.isLoading)
            expectNoEvents()
            if (cancelScope) {
                sut.viewModelScope.cancel()
            } else {
                walletGeneration++
            }
            feeEstimate.complete(Result.success(999u))
            advanceUntilIdle()

            expectNoEvents()
            assertEquals(sheet, sut.currentSheet.value)
            assertNull(sut.sendUiState.value.lightningFeeSats)
            assertNull(sut.sendUiState.value.onchainFeeUi.sats)
            assertFalse(sut.sendUiState.value.isLoading)
            if (cancelScope) assertTrue(estimateCancelled)
            assertNoNativeSend()

            whenever(lightningRepo.calculateTotalFee(any(), anyOrNull(), any(), anyOrNull(), anyOrNull(), any()))
                .thenReturn(Result.success(100u))
            whenever(lightningRepo.estimateRoutingFeesForAmount(any(), any())).thenReturn(Result.success(7u))
            sut.setSendEvent(SendEvent.AmountChange(2_000u))
            advanceUntilIdle()
            sut.setSendEvent(event)
            advanceUntilIdle()
            if (cancelScope) {
                assertEquals(1_000uL, sut.sendUiState.value.amount)
            } else {
                assertEquals(2_000uL, sut.sendUiState.value.amount)
                assertEquals(SendEffect.NavigateToConfirm, awaitItem())
                if (coinSelection) {
                    assertEquals(100L, sut.sendUiState.value.onchainFeeUi.sats)
                } else {
                    assertEquals(7L, sut.sendUiState.value.lightningFeeSats)
                }
            }
            expectNoEvents()
        }
        assertNoNativeSend()
    }

    private suspend fun assertNoNativeSend() {
        verify(lightningRepo, never()).sendOnChain(
            any(), any(), anyOrNull(), anyOrNull(), anyOrNull(), any(),
            anyOrNull(), any(), any(), any(), any(), anyOrNull(),
            anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull(), any(), any(),
            paykitAttemptId = anyOrNull(),
        )
        verify(lightningRepo, never()).payInvoice(any(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull())
    }

    @Test
    fun `amount continue shows loading and ignores duplicate request`() = test {
        val estimateStarted = CompletableDeferred<Unit>()
        val finishEstimate = CompletableDeferred<Unit>()
        whenever { hwWalletRepo.estimateFundingMiningFee(any(), any(), any(), any()) }.doSuspendableAnswer {
            estimateStarted.complete(Unit)
            finishEstimate.await()
            Result.success(250uL)
        }
        setSendState(
            SendUiState(
                address = REGTEST_ADDRESS,
                amount = 1_000uL,
                isAmountInputValid = true,
                hardwareWalletId = HARDWARE_WALLET_ID,
                hardwareAvailableSats = 50_000uL,
                payMethod = SendMethod.ONCHAIN,
                speed = TransactionSpeed.Medium,
            )
        )

        sut.setSendEvent(SendEvent.AmountContinue)
        sut.setSendEvent(SendEvent.AmountContinue)
        estimateStarted.await()

        assertTrue(sut.sendUiState.value.isLoading)

        finishEstimate.complete(Unit)
        advanceUntilIdle()

        assertFalse(sut.sendUiState.value.isLoading)
        verify(hwWalletRepo, times(1)).estimateFundingMiningFee(
            HARDWARE_WALLET_ID,
            REGTEST_ADDRESS,
            1_000uL,
            3uL,
        )
    }

    @Test
    fun `PaymentFailed with null hash still resolves pending`() = test {
        val paymentHash = "pending_hash"
        whenever(pendingPaymentRepo.isPending(paymentHash)).thenReturn(true)
        whenever(pendingPaymentRepo.isActive(paymentHash)).thenReturn(false)
        advanceUntilIdle()

        emitNodeEvent(
            Event.PaymentFailed(
                paymentId = paymentHash,
                paymentHash = null,
                reason = PaymentFailureReason.RETRIES_EXHAUSTED,
            ),
        )
        advanceUntilIdle()

        verify(pendingPaymentRepo).resolve(
            PendingPaymentResolution.Failure(
                paymentHash = paymentHash,
                reason = PaymentFailureReason.RETRIES_EXHAUSTED,
            ),
        )
        verify(quickPayRepo).signalCompletion(
            paymentId = paymentHash,
            paymentHash = null,
            success = false,
            feePaidMsat = null,
            failureReason = PaymentFailureReason.RETRIES_EXHAUSTED,
        )
    }

    @Test
    fun `PaymentFailed releases disk reservation when not pending`() = test {
        val paymentHash = "restart_hash"
        whenever(pendingPaymentRepo.isPending(paymentHash)).thenReturn(false)

        emitNodeEvent(
            Event.PaymentFailed(
                paymentId = "payment_id",
                paymentHash = paymentHash,
                reason = PaymentFailureReason.RETRIES_EXHAUSTED,
            ),
        )
        advanceUntilIdle()

        verify(quickPayRepo).signalCompletion(
            paymentId = "payment_id",
            paymentHash = paymentHash,
            success = false,
            feePaidMsat = null,
            failureReason = PaymentFailureReason.RETRIES_EXHAUSTED,
        )
        verify(pendingPaymentRepo, never()).resolve(any())
    }

    @Test
    fun `PaymentSuccessful clears disk reservation when not pending`() = test {
        val paymentHash = "restart_ok"
        whenever(pendingPaymentRepo.isPending(paymentHash)).thenReturn(false)
        whenever {
            quickPayRepo.signalCompletion(anyOrNull(), anyOrNull(), any(), anyOrNull(), anyOrNull())
        }.thenReturn(
            QuickPayCompletionOutcome(
                kind = QuickPayCompletionKind.SETTLED_SUCCESS,
                invoicePaymentHash = paymentHash,
            ),
        )

        emitNodeEvent(
            Event.PaymentSuccessful(
                paymentId = "payment_id",
                paymentHash = paymentHash,
                paymentPreimage = "preimage",
                feePaidMsat = 10uL,
            ),
        )
        advanceUntilIdle()

        inOrder(quickPayRepo, activityRepo) {
            verify(quickPayRepo).signalCompletion(
                paymentId = "payment_id",
                paymentHash = paymentHash,
                success = true,
                feePaidMsat = 10uL,
                failureReason = null,
            )
            verify(activityRepo).handlePaymentEvent(paymentHash)
        }
        verify(pendingPaymentRepo, never()).resolve(any())
    }

    @Test
    fun `a spark retry's success is not overwritten by the node's earlier failure`() = test {
        val paymentHash = "spark_retry_hash"
        whenever(lightningRepo.isSparkSend(paymentHash)).thenReturn(true)
        whenever(pendingPaymentRepo.isPending(paymentHash)).thenReturn(true)

        emitNodeEvent(
            Event.PaymentSuccessful(
                paymentId = paymentHash,
                paymentHash = paymentHash,
                paymentPreimage = "preimage",
                feePaidMsat = 0uL,
            ),
        )
        advanceUntilIdle()

        verify(activityRepo, never()).handlePaymentEvent(paymentHash)
        verify(pendingPaymentRepo).resolve(
            PendingPaymentResolution.Success(paymentHash = paymentHash, amountWithFeeSats = null),
        )
    }

    @Test
    fun `pending success still resolves if activity sync fails`() = test {
        val paymentHash = "pending_sync_fail"
        whenever(pendingPaymentRepo.isPending(paymentHash)).thenReturn(true)
        whenever(pendingPaymentRepo.isActive(paymentHash)).thenReturn(false)
        whenever { activityRepo.handlePaymentEvent(paymentHash) }.thenThrow(RuntimeException("core"))

        emitNodeEvent(
            Event.PaymentSuccessful(
                paymentId = "payment_id",
                paymentHash = paymentHash,
                paymentPreimage = "preimage",
                feePaidMsat = 10uL,
            ),
        )
        advanceUntilIdle()

        verify(pendingPaymentRepo).resolve(PendingPaymentResolution.Success(paymentHash))
    }

    @Test
    fun `pending failure still resolves if activity sync fails`() = test {
        val paymentHash = "pending_sync_fail_err"
        whenever(pendingPaymentRepo.isPending(paymentHash)).thenReturn(true)
        whenever(pendingPaymentRepo.isActive(paymentHash)).thenReturn(false)
        whenever { activityRepo.handlePaymentEvent(paymentHash) }.thenThrow(RuntimeException("core"))

        emitNodeEvent(
            Event.PaymentFailed(
                paymentId = "payment_id",
                paymentHash = paymentHash,
                reason = PaymentFailureReason.ROUTE_NOT_FOUND,
            ),
        )
        advanceUntilIdle()

        verify(pendingPaymentRepo).resolve(
            PendingPaymentResolution.Failure(
                paymentHash = paymentHash,
                reason = PaymentFailureReason.ROUTE_NOT_FOUND,
            )
        )
    }

    @Test
    fun `pending confirm lightning success keeps invoice amount`() = test {
        val paymentHash = "pending_confirm_hash"
        whenever(pendingPaymentRepo.isPending(paymentHash)).thenReturn(true)
        whenever(pendingPaymentRepo.isActive(paymentHash)).thenReturn(false)
        whenever {
            quickPayRepo.signalCompletion(anyOrNull(), anyOrNull(), any(), anyOrNull(), anyOrNull())
        }.thenReturn(QuickPayCompletionOutcome.None)
        advanceUntilIdle()

        emitNodeEvent(
            Event.PaymentSuccessful(
                paymentId = "payment_id",
                paymentHash = paymentHash,
                paymentPreimage = "preimage",
                feePaidMsat = 10uL,
            ),
        )
        advanceUntilIdle()

        verify(pendingPaymentRepo).resolve(PendingPaymentResolution.Success(paymentHash))
        verify(activityRepo, never()).findActivityByPaymentId(any(), any(), any(), any())
    }

    @Test
    fun `pending quickpay lightning success includes settled amount`() = test {
        val paymentHash = "pending_quickpay_hash"
        val activityV1 = mock<LightningActivity> {
            on { value } doReturn 500u
            on { fee } doReturn 0u
        }
        val activity = mock<BitkitActivity.Lightning> { on { v1 } doReturn activityV1 }
        whenever(pendingPaymentRepo.isPending(paymentHash)).thenReturn(true)
        whenever(pendingPaymentRepo.isActive(paymentHash)).thenReturn(false)
        whenever {
            quickPayRepo.signalCompletion(anyOrNull(), anyOrNull(), any(), anyOrNull(), anyOrNull())
        }.thenReturn(
            QuickPayCompletionOutcome(
                kind = QuickPayCompletionKind.SETTLED_SUCCESS,
                invoicePaymentHash = paymentHash,
            ),
        )
        whenever { activityRepo.findActivityByPaymentId(any(), any(), any(), any()) }
            .thenReturn(Result.success(activity))
        advanceUntilIdle()

        emitNodeEvent(
            Event.PaymentSuccessful(
                paymentId = "payment_id",
                paymentHash = paymentHash,
                paymentPreimage = "preimage",
                feePaidMsat = 10_000uL,
            ),
        )
        advanceUntilIdle()

        verify(pendingPaymentRepo).resolve(
            PendingPaymentResolution.Success(
                paymentHash = paymentHash,
                amountWithFeeSats = 510L,
            ),
        )
        verify(quickPayRepo).signalCompletion(
            paymentId = "payment_id",
            paymentHash = paymentHash,
            success = true,
            feePaidMsat = 10_000uL,
            failureReason = null,
        )
    }

    @Test
    fun `a Lightning payment made for Paykit shows its amount without the routing fee`() = test {
        val paymentHash = "010203"
        val activityV1 = mock<LightningActivity> {
            on { value } doReturn 3000u
            on { fee } doReturn 1u
        }
        val activity = mock<BitkitActivity.Lightning> { on { v1 } doReturn activityV1 }
        whenever { paykitRequests.lightningAmountSats(paymentHash) }.thenReturn(3000uL)
        whenever { activityRepo.findActivityByPaymentId(any(), any(), any(), any()) }
            .thenReturn(Result.success(activity))
        advanceUntilIdle()

        emitNodeEvent(
            Event.PaymentSuccessful(
                paymentId = "payment_id",
                paymentHash = paymentHash,
                paymentPreimage = "preimage",
                feePaidMsat = 1_000uL,
            ),
        )
        advanceUntilIdle()

        assertEquals(3_000L, sut.successSendUiState.value.sats)
    }

    @Test
    fun `in-flight QuickPay failure does not toast or navigate to confirm error`() = test {
        val bolt11 = "lnbcrt1quickpayfail"
        enableQuickPay()
        stubLightningScan(bolt11 = bolt11, amountSats = 500u)
        whenever {
            quickPayRepo.signalCompletion(anyOrNull(), anyOrNull(), any(), anyOrNull(), anyOrNull())
        }.thenReturn(
            QuickPayCompletionOutcome(
                kind = QuickPayCompletionKind.SETTLED_FAILURE,
                invoicePaymentHash = "010203",
                sessionNotified = true,
            ),
        )
        sut.onScanResult(bolt11)
        advanceUntilIdle()
        clearInvocations(toastManager)

        sut.sendEffect.test {
            emitNodeEvent(
                Event.PaymentFailed(
                    paymentId = "payment_id",
                    paymentHash = "010203",
                    reason = PaymentFailureReason.ROUTE_NOT_FOUND,
                ),
            )
            advanceUntilIdle()
            expectNoEvents()
        }
        verify(toastManager, never()).enqueue(any())
    }

    @Test
    fun `LNURL QuickPay failure with notified session does not toast`() = test {
        val paymentHash = "lnurlfetchedhash"
        whenever(pendingPaymentRepo.isPending(paymentHash)).thenReturn(false)
        whenever {
            quickPayRepo.signalCompletion(anyOrNull(), anyOrNull(), any(), anyOrNull(), anyOrNull())
        }.thenReturn(
            QuickPayCompletionOutcome(
                kind = QuickPayCompletionKind.SETTLED_FAILURE,
                invoicePaymentHash = paymentHash,
                sessionNotified = true,
            ),
        )
        setSendState(SendUiState(payMethod = SendMethod.LIGHTNING))
        sut.showSheet(Sheet.Send())
        advanceUntilIdle()
        clearInvocations(toastManager)

        sut.sendEffect.test {
            emitNodeEvent(
                Event.PaymentFailed(
                    paymentId = "payment_id",
                    paymentHash = paymentHash,
                    reason = PaymentFailureReason.ROUTE_NOT_FOUND,
                ),
            )
            advanceUntilIdle()
            expectNoEvents()
        }
        verify(toastManager, never()).enqueue(any())
    }

    @Test
    fun `unrelated failure still toasts while QuickPay send is open`() = test {
        val bolt11 = "lnbcrt1quickpayunrelated"
        whenever(context.getString(R.string.wallet__toast_payment_failed_title)).thenReturn("Payment failed")
        whenever(context.getString(R.string.wallet__payment_route_not_found)).thenReturn("no route")
        enableQuickPay()
        stubLightningScan(bolt11 = bolt11, amountSats = 500u)
        sut.onScanResult(bolt11)
        advanceUntilIdle()
        clearInvocations(toastManager)

        emitNodeEvent(
            Event.PaymentFailed(
                paymentId = "other_id",
                paymentHash = "deadbeef",
                reason = PaymentFailureReason.ROUTE_NOT_FOUND,
            ),
        )
        advanceUntilIdle()

        verify(toastManager).enqueue(
            check {
                assertEquals("PaymentFailedToast", it.testTag)
            }
        )
    }

    @Test
    fun `QuickPay failure still toasts after send sheet is hidden`() = test {
        val bolt11 = "lnbcrt1quickpayhiddenfail"
        whenever(context.getString(R.string.wallet__toast_payment_failed_title)).thenReturn("Payment failed")
        whenever(context.getString(R.string.wallet__payment_route_not_found)).thenReturn("no route")
        enableQuickPay()
        stubLightningScan(bolt11 = bolt11, amountSats = 500u)
        sut.onScanResult(bolt11)
        advanceUntilIdle()
        sut.hideSheet()
        clearInvocations(toastManager)

        emitNodeEvent(
            Event.PaymentFailed(
                paymentId = "payment_id",
                paymentHash = "010203",
                reason = PaymentFailureReason.ROUTE_NOT_FOUND,
            ),
        )
        advanceUntilIdle()

        verify(toastManager).enqueue(
            check {
                assertEquals("PaymentFailedToast", it.testTag)
            }
        )
    }

    @Test
    fun `pending QuickPay failure does not toast while send sheet is open`() = test {
        val bolt11 = "lnbcrt1quickpaypendingopen"
        val paymentHash = "010203"
        whenever(pendingPaymentRepo.isPending(paymentHash)).thenReturn(true)
        whenever(pendingPaymentRepo.isActive(paymentHash)).thenReturn(true)
        enableQuickPay()
        stubLightningScan(bolt11 = bolt11, amountSats = 500u)
        sut.onScanResult(bolt11)
        advanceUntilIdle()
        clearInvocations(toastManager)

        emitNodeEvent(
            Event.PaymentFailed(
                paymentId = "payment_id",
                paymentHash = paymentHash,
                reason = PaymentFailureReason.ROUTE_NOT_FOUND,
            ),
        )
        advanceUntilIdle()

        verify(toastManager, never()).enqueue(any())
    }

    @Test
    fun `pending QuickPay failure toasts after send sheet is replaced`() = test {
        val bolt11 = "lnbcrt1quickpaypendingreplaced"
        val paymentHash = "010203"
        whenever(context.getString(R.string.wallet__toast_payment_failed_title)).thenReturn("Payment failed")
        whenever(context.getString(R.string.wallet__toast_payment_failed_description)).thenReturn("failed")
        whenever(pendingPaymentRepo.isPending(paymentHash)).thenReturn(true)
        whenever(pendingPaymentRepo.isActive(paymentHash)).thenReturn(false)
        enableQuickPay()
        stubLightningScan(bolt11 = bolt11, amountSats = 500u)
        sut.onScanResult(bolt11)
        advanceUntilIdle()
        sut.showSheet(Sheet.ConnectionClosed)
        advanceTimeBy(TRANSITION_SCREEN_MS)
        advanceUntilIdle()
        clearInvocations(toastManager)

        emitNodeEvent(
            Event.PaymentFailed(
                paymentId = "payment_id",
                paymentHash = paymentHash,
                reason = PaymentFailureReason.ROUTE_NOT_FOUND,
            ),
        )
        advanceUntilIdle()

        verify(toastManager).enqueue(
            check {
                assertEquals("PendingPaymentFailedToast", it.testTag)
            }
        )
    }

    @Test
    fun `showSheet clears stale receive amount before presenting the receive sheet`() = test {
        var sheetWhenCleared: Sheet? = Sheet.Send()
        whenever(walletRepo.setBip21AmountSats(null)).thenAnswer { sheetWhenCleared = sut.currentSheet.value }

        val sheet = Sheet.Receive()
        sut.showSheet(sheet)
        advanceUntilIdle()

        verify(walletRepo).setBip21AmountSats(null)
        assertNull(sheetWhenCleared)
        assertEquals(sheet, sut.currentSheet.value)
    }

    @Test
    fun `showSheet keeps receive amount when presenting another sheet`() = test {
        sut.showSheet(Sheet.Send())
        advanceUntilIdle()

        verify(walletRepo, never()).setBip21AmountSats(anyOrNull())
    }

    @Test
    fun `received lightning payment closes the active receive sheet after wallet invoice is cleared`() = test {
        sut.showSheet(Sheet.Receive())
        advanceUntilIdle()
        walletState.value = WalletState(bolt11 = "settled-invoice")
        advanceUntilIdle()
        walletState.value = WalletState(bolt11 = "")
        advanceUntilIdle()

        emitNodeEvent(
            Event.PaymentReceived(
                paymentId = "payment-id",
                paymentHash = "payment-hash",
                amountMsat = 1_000uL,
                customRecords = emptyList(),
            ),
            settledReceiveInvoice = SettledReceiveInvoice("settled-invoice"),
        )
        advanceUntilIdle()

        assertNull(sut.currentSheet.value)
        verify(activityRepo).notifyPaymentActivityChanged()
        verify(activityRepo, never()).handlePaymentEvent("payment-hash")
        verify(notifyPaymentReceivedHandler).invoke(any())
    }

    @Test
    fun `late payment of a refreshed receive invoice closes the receive sheet and resets the request`() = test {
        sut.showSheet(Sheet.Receive())
        advanceUntilIdle()
        walletState.value = WalletState(bolt11 = "first-invoice", bolt11PaymentHash = "first-hash")
        advanceUntilIdle()
        walletState.value = WalletState(bolt11 = "refreshed-invoice", bolt11PaymentHash = "refreshed-hash")
        advanceUntilIdle()

        emitNodeEvent(
            Event.PaymentReceived(
                paymentId = "payment-id",
                paymentHash = "first-hash",
                amountMsat = 4_000_000uL,
                customRecords = emptyList(),
            ),
        )
        advanceUntilIdle()

        assertNull(sut.currentSheet.value)
        verify(walletRepo).resetReceiveRequest()
    }

    @Test
    fun `late payment of any invoice issued while receive is open closes the receive sheet`() = test {
        sut.showSheet(Sheet.Receive())
        advanceUntilIdle()
        walletState.value = WalletState(bolt11 = "opened-invoice", bolt11PaymentHash = "opened-hash")
        advanceUntilIdle()
        walletState.value = WalletState(bolt11 = "edited-invoice", bolt11PaymentHash = "edited-hash")
        advanceUntilIdle()
        walletState.value = WalletState(bolt11 = "refreshed-invoice", bolt11PaymentHash = "refreshed-hash")
        advanceUntilIdle()

        emitNodeEvent(
            Event.PaymentReceived(
                paymentId = "payment-id",
                paymentHash = "edited-hash",
                amountMsat = 4_000_000uL,
                customRecords = emptyList(),
            ),
        )
        advanceUntilIdle()

        assertNull(sut.currentSheet.value)
    }

    @Test
    fun `payment of an invoice issued for an earlier receive visit preserves the receive sheet`() = test {
        walletState.value = WalletState(bolt11 = "earlier-invoice", bolt11PaymentHash = "earlier-hash")
        sut.showSheet(Sheet.Receive())
        advanceUntilIdle()
        walletState.value = WalletState(bolt11 = "replaced-invoice", bolt11PaymentHash = "replaced-hash")
        advanceUntilIdle()
        sut.hideSheet()
        advanceUntilIdle()
        walletState.value = WalletState(bolt11 = "current-invoice", bolt11PaymentHash = "current-hash")
        val sheet = Sheet.Receive()
        sut.showSheet(sheet)
        advanceUntilIdle()

        emitNodeEvent(
            Event.PaymentReceived(
                paymentId = "payment-id",
                paymentHash = "replaced-hash",
                amountMsat = 4_000_000uL,
                customRecords = emptyList(),
            ),
        )
        advanceUntilIdle()

        assertEquals(sheet, sut.currentSheet.value)
    }

    @Test
    fun `onchain payment to an address issued while receive is open closes the receive sheet`() = test {
        walletState.value = WalletState(onchainAddress = "bcrt1qfirst")
        sut.showSheet(Sheet.Receive())
        advanceUntilIdle()
        walletState.value = WalletState(onchainAddress = "bcrt1qrotated")
        advanceUntilIdle()

        emitNodeEvent(
            event = Event.OnchainTransactionReceived(
                txid = "txid",
                details = TransactionDetails(amountSats = 4_000L, inputs = emptyList(), outputs = emptyList()),
            ),
            settledReceiveAddress = SettledReceiveAddress("bcrt1qrotated"),
        )
        advanceUntilIdle()

        assertNull(sut.currentSheet.value)
    }

    @Test
    fun `payment of the invoice cached before receive opened preserves the receive sheet`() = test {
        walletState.value = WalletState(
            bolt11 = "cached-invoice",
            bolt11PaymentHash = "cached-hash",
            onchainAddress = "bcrt1qfirst",
        )
        val sheet = Sheet.Receive()
        sut.showSheet(sheet)
        advanceUntilIdle()
        walletState.value = walletState.value.copy(onchainAddress = "bcrt1qrotated")
        advanceUntilIdle()
        walletState.value = WalletState(
            bolt11 = "opened-invoice",
            bolt11PaymentHash = "opened-hash",
            onchainAddress = "bcrt1qrotated",
        )
        advanceUntilIdle()

        emitNodeEvent(
            Event.PaymentReceived(
                paymentId = "payment-id",
                paymentHash = "cached-hash",
                amountMsat = 4_000_000uL,
                customRecords = emptyList(),
            ),
        )
        advanceUntilIdle()

        assertEquals(sheet, sut.currentSheet.value)
        verify(walletRepo, never()).resetReceiveRequest()
    }

    @Test
    fun `payment of an invoice the cache load publishes after receive opened preserves the receive sheet`() = test {
        whenever(cacheStore.data).thenReturn(flowOf(AppCacheData(bolt11 = "cached-invoice")))
        val sheet = Sheet.Receive()
        sut.showSheet(sheet)
        advanceUntilIdle()
        walletState.value = WalletState(bolt11 = "cached-invoice", bolt11PaymentHash = "cached-hash")
        advanceUntilIdle()
        walletState.value = WalletState(bolt11 = "opened-invoice", bolt11PaymentHash = "opened-hash")
        advanceUntilIdle()

        emitNodeEvent(
            Event.PaymentReceived(
                paymentId = "payment-id",
                paymentHash = "cached-hash",
                amountMsat = 4_000_000uL,
                customRecords = emptyList(),
            ),
        )
        advanceUntilIdle()

        assertEquals(sheet, sut.currentSheet.value)
    }

    @Test
    fun `pairing code requested while the receive sheet reads the cache replaces the pending receive`() = test {
        val releaseCache = CompletableDeferred<Unit>()
        whenever(cacheStore.data).thenReturn(
            flow {
                releaseCache.await()
                emit(AppCacheData())
            },
        )
        sut.showSheet(Sheet.Receive())
        runCurrent()
        assertNull(sut.currentSheet.value)

        needsPairingCode.value = true
        pairingCodeRequestId.value = 1L
        runCurrent()
        val pairingSheet = sut.currentSheet.value
        assertTrue(pairingSheet is Sheet.Hardware)
        releaseCache.complete(Unit)
        advanceUntilIdle()

        assertEquals(pairingSheet, sut.currentSheet.value)
        verify(walletRepo, never()).setBip21AmountSats(null)
    }

    @Test
    fun `onchain payment seen only in the outputs closes the receive sheet after the address rotated`() = test {
        walletState.value = WalletState(onchainAddress = "bcrt1qfirst")
        sut.showSheet(Sheet.Receive())
        advanceUntilIdle()
        walletState.value = WalletState(onchainAddress = "bcrt1qrotated")
        advanceUntilIdle()

        emitNodeEvent(
            event = Event.OnchainTransactionReceived(
                txid = "txid",
                details = TransactionDetails(
                    amountSats = 4_000L,
                    inputs = emptyList(),
                    outputs = listOf(TxOutput("", null, "bcrt1qfirst", 4_000L, 0u)),
                ),
            ),
        )
        advanceUntilIdle()

        assertNull(sut.currentSheet.value)
    }

    @Test
    fun `backups of the paykit store wait while the send sheet is open`() = test {
        sut.setIsAuthenticated(true)
        sut.showSheet(Sheet.Receive())
        advanceUntilIdle()
        verify(backupRepo, never()).setPayScreenOpen(true)

        sut.showSheet(Sheet.Send())
        advanceUntilIdle()
        val order = inOrder(backupRepo)
        order.verify(backupRepo).setPayScreenOpen(true)

        sut.hideSheet()
        advanceUntilIdle()
        order.verify(backupRepo).setPayScreenOpen(false)
    }

    @Test
    fun `backups of the paykit store wait for a payment only until its result shows`() = test {
        sut.setIsAuthenticated(true)
        sut.showSheet(Sheet.Send(SendRoute.QuickPay))
        advanceUntilIdle()
        val order = inOrder(backupRepo)
        order.verify(backupRepo).setPayScreenOpen(true)

        sut.onPaymentResultShown(true)
        advanceUntilIdle()
        order.verify(backupRepo).setPayScreenOpen(false)

        // The failed page leads back to the review, where the user can swipe again.
        sut.onPaymentResultShown(false)
        advanceUntilIdle()
        order.verify(backupRepo).setPayScreenOpen(true)
    }

    @Test
    fun `backups of the paykit store don't wait for a send sheet the lock covers`() = test {
        sut.setIsAuthenticated(true)
        sut.showSheet(Sheet.Send())
        advanceUntilIdle()
        val order = inOrder(backupRepo)
        order.verify(backupRepo).setPayScreenOpen(true)

        sut.setIsAuthenticated(false)
        advanceUntilIdle()
        order.verify(backupRepo).setPayScreenOpen(false)

        sut.setIsAuthenticated(true)
        advanceUntilIdle()
        order.verify(backupRepo).setPayScreenOpen(true)
    }

    @Test
    fun `hideSheet resets the receive request of the closed receive sheet`() = test {
        sut.showSheet(Sheet.Receive())
        advanceUntilIdle()
        verify(walletRepo, never()).resetReceiveRequest()

        sut.hideSheet()
        advanceUntilIdle()

        verify(walletRepo).resetReceiveRequest()
    }

    @Test
    fun `showSheet resets the receive request of the receive sheet it replaces`() = test {
        sut.showSheet(Sheet.Receive())
        advanceUntilIdle()

        sut.showSheet(Sheet.Pin())
        advanceUntilIdle()

        assertTrue(sut.currentSheet.value is Sheet.Pin)
        verify(walletRepo).resetReceiveRequest()
    }

    @Test
    fun `receive request is kept while the receive sheet stays open and other sheets close`() = test {
        sut.showSheet(Sheet.Pin())
        advanceUntilIdle()
        sut.hideSheet()
        advanceUntilIdle()
        sut.showSheet(Sheet.Receive())
        advanceUntilIdle()
        walletState.value = WalletState(bolt11 = "refreshed-invoice", bolt11PaymentHash = "refreshed-hash")
        advanceUntilIdle()

        verify(walletRepo, never()).resetReceiveRequest()
    }

    @Test
    fun `received unrelated lightning payment preserves the active receive sheet`() = test {
        val sheet = Sheet.Receive()
        sut.showSheet(sheet)
        advanceUntilIdle()

        emitNodeEvent(
            Event.PaymentReceived(
                paymentId = "payment-id",
                paymentHash = "unrelated-payment-hash",
                amountMsat = 1_000uL,
                customRecords = emptyList(),
            ),
        )
        advanceUntilIdle()

        assertEquals(sheet, sut.currentSheet.value)
        verify(activityRepo).notifyPaymentActivityChanged()
        verify(activityRepo, never()).handlePaymentEvent("unrelated-payment-hash")
    }

    @Test
    fun `received onchain payment closes the receive sheet for the settled address`() = test {
        val address = "bcrt1qsettled"
        walletState.value = WalletState(onchainAddress = address)
        sut.showSheet(Sheet.Receive())
        advanceUntilIdle()

        emitNodeEvent(
            event = Event.OnchainTransactionReceived(
                txid = "txid",
                details = TransactionDetails(amountSats = 1_000L, inputs = emptyList(), outputs = emptyList()),
            ),
            settledReceiveAddress = SettledReceiveAddress(address),
        )
        advanceUntilIdle()

        assertNull(sut.currentSheet.value)
    }

    @Test
    fun `received onchain payment preserves a receive sheet for another address`() = test {
        val sheet = Sheet.Receive()
        walletState.value = WalletState(onchainAddress = "bcrt1qcurrent")
        sut.showSheet(sheet)
        advanceUntilIdle()

        emitNodeEvent(
            event = Event.OnchainTransactionReceived(
                txid = "txid",
                details = TransactionDetails(amountSats = 1_000L, inputs = emptyList(), outputs = emptyList()),
            ),
            settledReceiveAddress = SettledReceiveAddress("bcrt1qold"),
        )
        advanceUntilIdle()

        assertTrue(sut.currentSheet.value === sheet)
    }

    @Test
    fun `received lightning payment preserves a non-receive sheet`() = test {
        val sheet = Sheet.Pin()
        walletState.value = WalletState(bolt11 = "settled-invoice")
        sut.showSheet(sheet)
        advanceUntilIdle()

        emitNodeEvent(
            Event.PaymentReceived(
                paymentId = "payment-id",
                paymentHash = "payment-hash",
                amountMsat = 1_000uL,
                customRecords = emptyList(),
            ),
            settledReceiveInvoice = SettledReceiveInvoice("settled-invoice"),
        )
        advanceUntilIdle()

        assertEquals(sheet, sut.currentSheet.value)
    }

    @Test
    fun `local RBF publication during receipt lookup cannot interrupt the boost success toast`() = test {
        val entered = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        var published = false
        whenever(activityRepo.isReceivedTransaction("original")).doSuspendableAnswer {
            entered.complete(Unit)
            resume.await()
            false
        }
        whenever(activityRepo.isLocalRbfBoost("original")).thenAnswer { published }
        advanceUntilIdle()
        emitNodeEvent(Event.OnchainTransactionReplaced("original", listOf("replacement")))
        runCurrent()
        assertTrue(entered.isCompleted)
        published = true
        resume.complete(Unit)
        advanceUntilIdle()
        verify(toastManager, never()).enqueue(argThat { testTag == "TransactionReplacedToast" })
        verify(activityRepo).handleOnchainTransactionReplaced("original", listOf("replacement"))
    }

    @Test
    fun `external replacement still shows incoming and outgoing notifications`() = test {
        advanceUntilIdle()
        for (received in listOf(false, true)) {
            val txid = "external-$received"
            whenever(activityRepo.isReceivedTransaction(txid)).thenReturn(received)
            whenever(activityRepo.isLocalRbfBoost(txid)).thenReturn(false)
            emitNodeEvent(Event.OnchainTransactionReplaced(txid, listOf("replacement-$received")))
            advanceUntilIdle()
            val expectedTag = if (received) "ReceivedTransactionReplacedToast" else "TransactionReplacedToast"
            verify(toastManager).enqueue(argThat { testTag == expectedTag })
        }
    }

    @Test
    fun `confirmed-only onchain receive shows the sheet after updating the activity`() = test {
        val sheetDetails = NewTransactionSheetDetails(
            type = NewTransactionSheetType.ONCHAIN,
            direction = NewTransactionSheetDirection.RECEIVED,
            paymentHashOrTxId = "confirmed-txid",
            sats = 1_000L,
        )
        whenever(notifyPaymentReceivedHandler(any()))
            .thenReturn(Result.success(NotifyPaymentReceived.Result.ShowSheet(sheetDetails)))
        val details = TransactionDetails(amountSats = 1_000L, inputs = emptyList(), outputs = emptyList())

        emitNodeEvent(
            Event.OnchainTransactionConfirmed(
                txid = "confirmed-txid",
                blockHash = "block-hash",
                blockHeight = 100u,
                confirmationTime = 0uL,
                details = details,
            ),
        )
        advanceUntilIdle()

        val expectedCommand = NotifyPaymentReceived.Command.Onchain(
            txid = "confirmed-txid",
            details = details,
            confirmationTime = 0uL,
            blockHeight = 100u,
        )
        inOrder(activityRepo, notifyPaymentReceivedHandler) {
            verify(activityRepo).handleOnchainTransactionConfirmed("confirmed-txid", details)
            verify(notifyPaymentReceivedHandler).invoke(expectedCommand)
            verify(notifyPaymentReceivedHandler).present(eq(expectedCommand), any(), any())
        }
        assertEquals(sheetDetails, sut.transactionSheet.value)
    }

    @Test
    fun `first onchain sync after restore marks unseen activities seen and clears the pending flag`() = test {
        settingsData.value = SettingsData(pendingRestoreActivitySeenSince = RESTORE_STARTED_AT)
        whenever {
            activityRepo.markAllUnseenActivitiesAsSeen(eq(RESTORE_STARTED_AT.toULong()))
        }.thenReturn(Result.success(Unit))

        emitNodeEvent(Event.SyncCompleted(syncType = SyncType.ONCHAIN_WALLET, syncedBlockHeight = 100u))
        advanceUntilIdle()

        inOrder(activityRepo, settingsStore) {
            verify(activityRepo).markAllUnseenActivitiesAsSeen(eq(RESTORE_STARTED_AT.toULong()))
            verify(settingsStore).update(any())
        }
        assertFalse(settingsData.value.pendingRestoreActivitySeen)
        assertEquals(100L, settingsData.value.restoreSyncedBlockHeight)
    }

    @Test
    fun `restore marks activities seen only once the extra wallets synced too`() = test {
        settingsData.value = SettingsData(pendingRestoreActivitySeenSince = RESTORE_STARTED_AT)
        whenever(lightningRepo.hasAdditionalWallets()).thenReturn(Result.success(true))
        whenever(activityRepo.markAllUnseenActivitiesAsSeen(eq(RESTORE_STARTED_AT.toULong())))
            .thenReturn(Result.success(Unit))

        emitNodeEvent(Event.SyncCompleted(syncType = SyncType.ONCHAIN_WALLET, syncedBlockHeight = 100u))
        advanceUntilIdle()
        verify(activityRepo, never()).markAllUnseenActivitiesAsSeen(any())
        assertTrue(settingsData.value.pendingRestoreActivitySeen)

        emitNodeEvent(Event.SyncCompleted(syncType = SyncType.ADDITIONAL_ONCHAIN_WALLETS, syncedBlockHeight = 98u))
        advanceUntilIdle()
        verify(activityRepo).markAllUnseenActivitiesAsSeen(eq(RESTORE_STARTED_AT.toULong()))
        assertFalse(settingsData.value.pendingRestoreActivitySeen)
        assertEquals(98L, settingsData.value.restoreSyncedBlockHeight)
    }

    @Test
    fun `migration completes only once the extra wallets synced too`() = test {
        whenever(migrationService.isRestoringFromRNRemoteBackup).thenReturn(MutableStateFlow(false))
        whenever(migrationService.needsPostMigrationSync()).thenReturn(true)
        whenever(lightningRepo.hasAdditionalWallets()).thenReturn(Result.success(true))
        whenever(activityRepo.syncLdkNodePayments()).thenReturn(Result.success(Unit))
        whenever(activityRepo.markAllUnseenActivitiesAsSeen()).thenReturn(Result.success(Unit))

        emitNodeEvent(Event.SyncCompleted(syncType = SyncType.ONCHAIN_WALLET, syncedBlockHeight = 100u))
        emitNodeEvent(Event.SyncCompleted(syncType = SyncType.LIGHTNING_WALLET, syncedBlockHeight = 100u))
        advanceUntilIdle()
        verify(activityRepo, never()).syncLdkNodePayments()

        emitNodeEvent(Event.SyncCompleted(syncType = SyncType.ADDITIONAL_ONCHAIN_WALLETS, syncedBlockHeight = 98u))
        advanceUntilIdle()
        verify(activityRepo, atLeastOnce()).syncLdkNodePayments()
    }

    @Test
    fun `restore waits for the wallet sync when the extra wallets sync first`() = test {
        settingsData.value = SettingsData(pendingRestoreActivitySeenSince = RESTORE_STARTED_AT)
        whenever(lightningRepo.hasAdditionalWallets()).thenReturn(Result.success(true))
        whenever(activityRepo.markAllUnseenActivitiesAsSeen(eq(RESTORE_STARTED_AT.toULong())))
            .thenReturn(Result.success(Unit))

        emitNodeEvent(Event.SyncCompleted(syncType = SyncType.ADDITIONAL_ONCHAIN_WALLETS, syncedBlockHeight = 98u))
        advanceUntilIdle()
        verify(activityRepo, never()).markAllUnseenActivitiesAsSeen(any())

        emitNodeEvent(Event.SyncCompleted(syncType = SyncType.ONCHAIN_WALLET, syncedBlockHeight = 100u))
        advanceUntilIdle()
        verify(activityRepo).markAllUnseenActivitiesAsSeen(eq(RESTORE_STARTED_AT.toULong()))
        assertEquals(98L, settingsData.value.restoreSyncedBlockHeight)
    }

    @Test
    fun `restore waits again for extra wallets added back after all were removed`() = test {
        settingsData.value = SettingsData(pendingRestoreActivitySeenSince = RESTORE_STARTED_AT)
        whenever(lightningRepo.hasAdditionalWallets()).thenReturn(Result.success(true))
        whenever(activityRepo.markAllUnseenActivitiesAsSeen(eq(RESTORE_STARTED_AT.toULong())))
            .thenReturn(Result.success(Unit))
        emitNodeEvent(Event.SyncCompleted(syncType = SyncType.ADDITIONAL_ONCHAIN_WALLETS, syncedBlockHeight = 98u))
        advanceUntilIdle()

        whenever(lightningRepo.hasAdditionalWallets()).thenReturn(Result.success(false))
        emitNodeEvent(Event.SyncCompleted(syncType = SyncType.ONCHAIN_WALLET, syncedBlockHeight = 100u))
        advanceUntilIdle()
        verify(activityRepo, times(1)).markAllUnseenActivitiesAsSeen(eq(RESTORE_STARTED_AT.toULong()))

        settingsData.value = SettingsData(pendingRestoreActivitySeenSince = RESTORE_STARTED_AT)
        whenever(lightningRepo.hasAdditionalWallets()).thenReturn(Result.success(true))
        emitNodeEvent(Event.SyncCompleted(syncType = SyncType.ONCHAIN_WALLET, syncedBlockHeight = 101u))
        advanceUntilIdle()
        verify(activityRepo, times(1)).markAllUnseenActivitiesAsSeen(eq(RESTORE_STARTED_AT.toULong()))

        emitNodeEvent(Event.SyncCompleted(syncType = SyncType.ADDITIONAL_ONCHAIN_WALLETS, syncedBlockHeight = 101u))
        advanceUntilIdle()
        verify(activityRepo, times(2)).markAllUnseenActivitiesAsSeen(eq(RESTORE_STARTED_AT.toULong()))
        assertEquals(101L, settingsData.value.restoreSyncedBlockHeight)
    }

    @Test
    fun `restore does not count syncs from before a node restart or when the wallets are unknown`() = test {
        settingsData.value = SettingsData(pendingRestoreActivitySeenSince = RESTORE_STARTED_AT)
        val nodeState = lightningRepo.lightningState as MutableStateFlow<LightningState>
        nodeState.value = LightningState(nodeLifecycleState = NodeLifecycleState.Running)
        whenever(lightningRepo.hasAdditionalWallets()).thenReturn(Result.success(true))
        whenever(activityRepo.markAllUnseenActivitiesAsSeen(eq(RESTORE_STARTED_AT.toULong())))
            .thenReturn(Result.success(Unit))
        advanceUntilIdle()

        emitNodeEvent(Event.SyncCompleted(syncType = SyncType.ONCHAIN_WALLET, syncedBlockHeight = 100u))
        advanceUntilIdle()
        nodeState.value = LightningState(nodeLifecycleState = NodeLifecycleState.Stopped)
        advanceUntilIdle()
        nodeState.value = LightningState(nodeLifecycleState = NodeLifecycleState.Running)
        advanceUntilIdle()
        emitNodeEvent(Event.SyncCompleted(syncType = SyncType.ADDITIONAL_ONCHAIN_WALLETS, syncedBlockHeight = 100u))
        advanceUntilIdle()
        verify(activityRepo, never()).markAllUnseenActivitiesAsSeen(any())

        whenever(lightningRepo.hasAdditionalWallets()).thenReturn(Result.failure(AppError("node not set up")))
        emitNodeEvent(Event.SyncCompleted(syncType = SyncType.ONCHAIN_WALLET, syncedBlockHeight = 101u))
        advanceUntilIdle()
        verify(activityRepo, never()).markAllUnseenActivitiesAsSeen(any())
        assertTrue(settingsData.value.pendingRestoreActivitySeen)
    }

    @Test
    fun `restore prunes empty address types only once the extra wallets synced too`() = test {
        settingsData.value = SettingsData(pendingRestoreAddressTypePrune = true)
        whenever(lightningRepo.hasAdditionalWallets()).thenReturn(Result.success(true))
        whenever(walletRepo.pruneEmptyAddressTypesAfterRestore()).thenReturn(Result.success(Unit))

        emitNodeEvent(Event.SyncCompleted(syncType = SyncType.ONCHAIN_WALLET, syncedBlockHeight = 100u))
        advanceUntilIdle()
        verify(walletRepo, never()).pruneEmptyAddressTypesAfterRestore()
        assertTrue(settingsData.value.pendingRestoreAddressTypePrune)

        emitNodeEvent(Event.SyncCompleted(syncType = SyncType.ADDITIONAL_ONCHAIN_WALLETS, syncedBlockHeight = 100u))
        advanceUntilIdle()
        verify(walletRepo).pruneEmptyAddressTypesAfterRestore()
        assertFalse(settingsData.value.pendingRestoreAddressTypePrune)
    }

    @Test
    fun `first onchain sync after restore keeps the pending flag when marking activities seen fails`() = test {
        settingsData.value = SettingsData(pendingRestoreActivitySeenSince = RESTORE_STARTED_AT)
        whenever { activityRepo.markAllUnseenActivitiesAsSeen(eq(RESTORE_STARTED_AT.toULong())) }
            .thenReturn(Result.failure(AppError("mark seen failed")))

        emitNodeEvent(Event.SyncCompleted(syncType = SyncType.ONCHAIN_WALLET, syncedBlockHeight = 100u))
        advanceUntilIdle()

        verify(activityRepo).markAllUnseenActivitiesAsSeen(eq(RESTORE_STARTED_AT.toULong()))
        assertTrue(settingsData.value.pendingRestoreActivitySeen)
        assertEquals(0L, settingsData.value.restoreSyncedBlockHeight)
    }

    @Test
    fun `a later onchain sync during the restore sweep does not overwrite the restore tip`() = test {
        settingsData.value = SettingsData(pendingRestoreActivitySeenSince = RESTORE_STARTED_AT)
        val sweep = CompletableDeferred<Unit>()
        whenever { activityRepo.markAllUnseenActivitiesAsSeen(eq(RESTORE_STARTED_AT.toULong())) }
            .doSuspendableAnswer {
                sweep.await()
                Result.success(Unit)
            }

        emitNodeEvent(Event.SyncCompleted(syncType = SyncType.ONCHAIN_WALLET, syncedBlockHeight = 100u))
        runCurrent()
        emitNodeEvent(Event.SyncCompleted(syncType = SyncType.ONCHAIN_WALLET, syncedBlockHeight = 101u))
        runCurrent()
        sweep.complete(Unit)
        advanceUntilIdle()

        verify(activityRepo).markAllUnseenActivitiesAsSeen(eq(RESTORE_STARTED_AT.toULong()))
        assertEquals(100L, settingsData.value.restoreSyncedBlockHeight)
        assertFalse(settingsData.value.pendingRestoreActivitySeen)
    }

    @Test
    fun `lightning sync after restore keeps the pending flag and activities untouched`() = test {
        settingsData.value = SettingsData(pendingRestoreActivitySeenSince = RESTORE_STARTED_AT)

        emitNodeEvent(Event.SyncCompleted(syncType = SyncType.LIGHTNING_WALLET, syncedBlockHeight = 100u))
        advanceUntilIdle()

        verify(activityRepo, never()).markAllUnseenActivitiesAsSeen(anyOrNull())
        assertTrue(settingsData.value.pendingRestoreActivitySeen)
    }

    @Test
    fun `background tag retry does not sweep new activities or restart the node`() = test {
        whenever(migrationService.isRestoringFromRNRemoteBackup).thenReturn(MutableStateFlow(false))
        whenever(migrationService.needsPostMigrationSync()).thenReturn(false)
        whenever(migrationService.shouldRetryPendingMigrationData(any())).thenReturn(true)
        whenever(migrationService.canCleanupAfterMigration).thenReturn(false)

        emitNodeEvent(Event.SyncCompleted(syncType = SyncType.ONCHAIN_WALLET, syncedBlockHeight = 100u))
        advanceUntilIdle()

        verify(migrationService).reapplyMetadataAfterSync()
        verify(activityRepo, never()).markAllUnseenActivitiesAsSeen(anyOrNull())
        verify(lightningRepo, never()).stop()
        verify(migrationService, never()).cleanupAfterMigration()
    }

    @Test
    fun `sync events during migration backoff do not reapply metadata or rebuild payment history`() = test {
        whenever(migrationService.isRestoringFromRNRemoteBackup).thenReturn(MutableStateFlow(false))
        whenever(migrationService.needsPostMigrationSync()).thenReturn(false)
        whenever(migrationService.shouldRetryPendingMigrationData(any())).thenReturn(false)

        repeat(6) {
            emitNodeEvent(Event.SyncCompleted(syncType = SyncType.ONCHAIN_WALLET, syncedBlockHeight = 100u))
            advanceUntilIdle()
        }

        verify(migrationService, never()).reapplyMetadataAfterSync()
        verify(lightningRepo, never()).getPayments()
        verify(activityRepo, never()).markAllUnseenActivitiesAsSeen(anyOrNull())
        verify(migrationService, never()).cleanupAfterMigration()
    }

    @Test
    fun `migration completion rechecks pending channels after startup releases the lock`() = test {
        whenever(migrationService.isRestoringFromRNRemoteBackup).thenReturn(MutableStateFlow(false))
        val startup = CompletableDeferred<Unit>()
        whenever(migrationService.lockChannelMigration()).doSuspendableAnswer { startup.await() }
        whenever(migrationService.needsPostMigrationSync()).thenReturn(true)
        whenever(lightningRepo.getPayments()).thenReturn(Result.success(emptyList()))
        whenever(activityRepo.markAllUnseenActivitiesAsSeen()).thenReturn(Result.success(Unit))
        whenever(migrationService.peekPendingChannelMigration()).thenReturn(
            PendingChannelMigration(byteArrayOf(1), listOf(byteArrayOf(2))),
        )

        emitNodeEvent(Event.SyncCompleted(syncType = SyncType.ONCHAIN_WALLET, syncedBlockHeight = 100u))
        runCurrent()
        verify(lightningRepo, never()).stop()
        whenever(migrationService.peekPendingChannelMigration()).thenReturn(null)
        whenever(walletRepo.syncNodeAndWallet()).thenReturn(Result.success(Unit))
        startup.complete(Unit)
        advanceUntilIdle()

        verify(lightningRepo, never()).stop()
        verify(migrationService).unlockChannelMigration()
        verify(migrationService).setNeedsPostMigrationSync(false)
    }

    @Test
    fun `pending channel migration is kept when the node stays running after stop`() = test {
        val nodeState = MutableStateFlow(LightningState(nodeLifecycleState = NodeLifecycleState.Running))
        whenever(lightningRepo.lightningState).thenReturn(nodeState)
        whenever(lightningRepo.getPayments()).thenReturn(Result.success(emptyList()))
        whenever(lightningRepo.stop()).thenReturn(Result.success(Unit))
        whenever(activityRepo.markAllUnseenActivitiesAsSeen()).thenReturn(Result.success(Unit))
        whenever(migrationService.needsPostMigrationSync()).thenReturn(true)
        whenever(migrationService.peekPendingChannelMigration()).thenReturn(
            PendingChannelMigration(byteArrayOf(1), listOf(byteArrayOf(2))),
        )

        emitNodeEvent(Event.SyncCompleted(syncType = SyncType.ONCHAIN_WALLET, syncedBlockHeight = 100u))
        advanceUntilIdle()

        verify(lightningRepo, never()).start(
            any(),
            anyOrNull(),
            any(),
            anyOrNull(),
            anyOrNull(),
            anyOrNull(),
            anyOrNull(),
            any(),
            any(),
            anyOrNull(),
        )
        verify(migrationService, never()).consumePendingChannelMigration()
    }

    @Test
    fun `onchain sync without a pending restore leaves unseen activities untouched`() = test {
        emitNodeEvent(Event.SyncCompleted(syncType = SyncType.ONCHAIN_WALLET, syncedBlockHeight = 100u))
        advanceUntilIdle()

        verify(activityRepo, never()).markAllUnseenActivitiesAsSeen(anyOrNull())
        verify(settingsStore, never()).update(any())
    }

    @Test
    fun `confirmed-only onchain receive skips the handler during migration`() = test {
        whenever(migrationService.needsPostMigrationSync()).thenReturn(true)

        emitNodeEvent(
            Event.OnchainTransactionConfirmed(
                txid = "confirmed-txid",
                blockHash = "block-hash",
                blockHeight = 100u,
                confirmationTime = 0uL,
                details = TransactionDetails(amountSats = 1_000L, inputs = emptyList(), outputs = emptyList()),
            ),
        )
        advanceUntilIdle()

        verify(notifyPaymentReceivedHandler, never()).invoke(any())
        assertEquals(NewTransactionSheetDetails.EMPTY, sut.transactionSheet.value)
    }

    @Test
    fun `received lightning payment is claimed by the UI while foregrounded`() = test {
        val details = NewTransactionSheetDetails(
            type = NewTransactionSheetType.LIGHTNING,
            direction = NewTransactionSheetDirection.RECEIVED,
            paymentHashOrTxId = "payment-hash",
            sats = 1L,
        )
        whenever(notifyPaymentReceivedHandler(any()))
            .thenReturn(Result.success(NotifyPaymentReceived.Result.ShowSheet(details)))
        whenever(notifyPaymentReceivedHandler.present(any(), any(), any())).thenAnswer {
            it.getArgument<() -> Unit>(2).invoke()
            true
        }
        App.currentActivity = CurrentActivity().also { it.onActivityStarted(mock<Activity>()) }

        emitNodeEvent(
            Event.PaymentReceived(
                paymentId = "payment-id",
                paymentHash = "payment-hash",
                amountMsat = 1_000uL,
                customRecords = emptyList(),
            ),
        )
        advanceUntilIdle()

        verify(notifyPaymentReceivedHandler).present(any(), any(), any())
        assertEquals(details, sut.transactionSheet.value)
    }

    @Test
    fun `received lightning payment uses the UI handoff after the app backgrounds`() = test {
        val details = NewTransactionSheetDetails(
            type = NewTransactionSheetType.LIGHTNING,
            direction = NewTransactionSheetDirection.RECEIVED,
            paymentHashOrTxId = "payment-hash",
            sats = 1L,
        )
        whenever(notifyPaymentReceivedHandler(any()))
            .thenReturn(Result.success(NotifyPaymentReceived.Result.ShowSheet(details)))
        whenever(notifyPaymentReceivedHandler.present(any(), any(), any())).thenAnswer {
            it.getArgument<() -> Unit>(2).invoke()
            true
        }
        App.currentActivity = CurrentActivity()

        emitNodeEvent(
            Event.PaymentReceived(
                paymentId = "payment-id",
                paymentHash = "payment-hash",
                amountMsat = 1_000uL,
                customRecords = emptyList(),
            ),
        )
        advanceUntilIdle()

        verify(notifyPaymentReceivedHandler).present(any(), any(), any())
        assertEquals(details, sut.transactionSheet.value)
    }

    @Test
    fun `received lightning payment skips the sheet when the service owns the presentation`() = test {
        val details = NewTransactionSheetDetails(
            type = NewTransactionSheetType.LIGHTNING,
            direction = NewTransactionSheetDirection.RECEIVED,
            paymentHashOrTxId = "payment-hash",
            sats = 1L,
        )
        whenever(notifyPaymentReceivedHandler(any()))
            .thenReturn(Result.success(NotifyPaymentReceived.Result.ShowSheet(details)))
        whenever(notifyPaymentReceivedHandler.present(any(), any(), any())).thenReturn(false)
        App.currentActivity = CurrentActivity()

        emitNodeEvent(
            Event.PaymentReceived(
                paymentId = "payment-id",
                paymentHash = "payment-hash",
                amountMsat = 1_000uL,
                customRecords = emptyList(),
            ),
        )
        advanceUntilIdle()

        verify(notifyPaymentReceivedHandler).present(any(), any(), any())
        assertEquals(NewTransactionSheetDetails.EMPTY, sut.transactionSheet.value)
    }

    @Test
    fun `received lightning payment preserves a receive sheet opened during activity sync`() = test {
        val processingStarted = CompletableDeferred<Unit>()
        val resumeProcessing = CompletableDeferred<Unit>()
        whenever(activityRepo.notifyPaymentActivityChanged()).doSuspendableAnswer {
            processingStarted.complete(Unit)
            resumeProcessing.await()
        }
        sut.showSheet(Sheet.Receive())
        advanceUntilIdle()
        walletState.value = WalletState(bolt11 = "settled-invoice")
        advanceUntilIdle()

        emitNodeEvent(
            event = Event.PaymentReceived(
                paymentId = "payment-id",
                paymentHash = "payment-hash",
                amountMsat = 1_000uL,
                customRecords = emptyList(),
            ),
            settledReceiveInvoice = SettledReceiveInvoice("settled-invoice"),
        )
        processingStarted.await()

        walletState.value = WalletState(bolt11 = "replacement-invoice")
        val replacementSheet = Sheet.Receive()
        sut.showSheet(replacementSheet)
        advanceUntilIdle()
        resumeProcessing.complete(Unit)
        advanceUntilIdle()

        assertTrue(sut.currentSheet.value === replacementSheet)
    }

    @Test
    fun `received lightning payment dismisses the settled receive sheet before activity sync`() = test {
        val processingStarted = CompletableDeferred<Unit>()
        val resumeProcessing = CompletableDeferred<Unit>()
        whenever(activityRepo.notifyPaymentActivityChanged()).doSuspendableAnswer {
            processingStarted.complete(Unit)
            resumeProcessing.await()
        }
        val receiveSheet = Sheet.Receive()
        sut.showSheet(receiveSheet)
        advanceUntilIdle()
        walletState.value = WalletState(bolt11 = "settled-invoice")
        advanceUntilIdle()

        emitNodeEvent(
            event = Event.PaymentReceived(
                paymentId = "payment-id",
                paymentHash = "payment-hash",
                amountMsat = 1_000uL,
                customRecords = emptyList(),
            ),
            settledReceiveInvoice = SettledReceiveInvoice("settled-invoice"),
        )
        processingStarted.await()
        assertNull(sut.currentSheet.value)

        walletState.value = WalletState(bolt11 = "replacement-invoice")
        advanceUntilIdle()
        resumeProcessing.complete(Unit)
        advanceUntilIdle()

        assertNull(sut.currentSheet.value)
    }

    @Test
    fun `main scanner lightning scan opens send sheet`() = test {
        val bolt11 = "lnbcrt1scanner"
        stubLightningScan(bolt11 = bolt11, amountSats = 500u)

        sut.showScannerSheet()
        sut.onScannerSheetResult(bolt11)
        advanceUntilIdle()

        assertEquals(Sheet.Send(SendRoute.Confirm), sut.currentSheet.value)
    }

    @Test
    fun `scanner result does not discard a queued locked scan`() = test {
        val queuedInvoice = "lnbcrt1queuedbeforescanner"
        val scannerInvoice = "lnbcrt1scannerauthresult"
        settingsData.value = SettingsData(isPinEnabled = true)
        stubLightningScan(bolt11 = queuedInvoice, amountSats = 500u)
        stubLightningScan(bolt11 = scannerInvoice, amountSats = 600u)

        sut.onScanResult(queuedInvoice)
        sut.showScannerSheet()
        advanceUntilIdle()
        sut.setIsAuthenticated(true)

        sut.onScannerSheetResult(scannerInvoice)
        sut.currentSheet.first { it is Sheet.Send }

        assertEquals(600u, sut.sendUiState.value.amount)

        sut.hideSheet()
        sut.currentSheet.first { it is Sheet.Send && sut.sendUiState.value.amount == 500uL }

        assertEquals(500u, sut.sendUiState.value.amount)
    }

    @Test
    fun `custom scanner result flushes a queued locked scan`() = test {
        val queuedInvoice = "lnbcrt1queuedbeforecustomscanner"
        val customResult = "pubky-custom-result"
        var receivedResult: String? = null
        settingsData.value = SettingsData(isPinEnabled = true)
        stubLightningScan(bolt11 = queuedInvoice, amountSats = 500u)

        sut.onScanResult(queuedInvoice)
        sut.showScannerSheet(onResult = { receivedResult = it })
        advanceUntilIdle()
        sut.setIsAuthenticated(true)

        sut.onScannerSheetResult(customResult)
        advanceUntilIdle()
        sut.currentSheet.first { it is Sheet.Send }

        assertEquals(customResult, receivedResult)
        assertEquals(500u, sut.sendUiState.value.amount)
    }

    @Test
    fun `main scanner zero amount lightning scan opens amount sheet`() = test {
        val bolt11 = "lnbcrt1zeroamount"
        stubLightningScan(bolt11 = bolt11, amountSats = 0u)

        sut.showScannerSheet()
        sut.onScannerSheetResult(bolt11)
        advanceUntilIdle()

        assertEquals(Sheet.Send(SendRoute.Amount), sut.currentSheet.value)
    }

    @Test
    fun `main scanner onchain scan with payable amount opens confirm sheet`() = test {
        val input = stubOnchainAmountScan(amountSats = 10_000u)

        sut.showScannerSheet()
        sut.onScannerSheetResult(input)
        advanceUntilIdle()

        assertEquals(Sheet.Send(SendRoute.Confirm), sut.currentSheet.value)
        val state = sut.sendUiState.value
        assertEquals(10_000uL, state.amount)
        assertEquals(SendMethod.ONCHAIN, state.payMethod)
        assertTrue(state.isAmountInputValid)
        assertFalse(state.isAmountEditable)
    }

    @Test
    fun `main scanner onchain scan without amount opens amount sheet`() = test {
        val input = stubOnchainAmountScan(amountSats = 0u)

        sut.showScannerSheet()
        sut.onScannerSheetResult(input)
        advanceUntilIdle()

        assertEquals(Sheet.Send(SendRoute.Amount), sut.currentSheet.value)
        assertTrue(sut.sendUiState.value.isAmountEditable)
    }

    @Test
    fun `main scanner onchain scan with dust amount shows the minimum without opening send`() = test {
        val input = stubOnchainAmountScan(amountSats = Defaults.dustLimit.toULong())
        whenever(formatMoneyValue(any())).thenReturn("547 sats")

        sut.showScannerSheet()
        sut.onScannerSheetResult(input)
        advanceUntilIdle()

        assertFalse(sut.currentSheet.value is Sheet.Send)
        val toasts = argumentCaptor<Toast>()
        verify(toastManager, atLeast(1)).enqueue(toasts.capture())
        assertTrue(toasts.allValues.any { it.testTag == "AmountTooLowToast" })
    }

    @Test
    fun `main scanner onchain scan with amount opens confirm sheet for manual coin selection`() = test {
        settingsData.update { it.copy(coinSelectAuto = false) }
        val input = stubOnchainAmountScan(amountSats = 10_000u)

        sut.showScannerSheet()
        sut.onScannerSheetResult(input)
        advanceUntilIdle()

        assertEquals(Sheet.Send(SendRoute.Confirm), sut.currentSheet.value)
        assertEquals(10_000uL, sut.sendUiState.value.amount)
        assertFalse(sut.sendUiState.value.isAmountEditable)

        sut.setSendEvent(SendEvent.AmountChange(5_000u))
        advanceUntilIdle()

        assertEquals(10_000uL, sut.sendUiState.value.amount)
    }

    @Test
    fun `send sheet onchain address with payable amount navigates to confirm`() = test {
        val input = stubOnchainAmountScan(amountSats = 10_000u)

        sut.showSheet(Sheet.Send())
        advanceUntilIdle()
        sut.sendEffect.test {
            sut.setSendEvent(SendEvent.AddressContinue(input))
            advanceUntilIdle()

            assertEquals(SendEffect.NavigateToConfirm, awaitItem())
            cancelAndIgnoreRemainingEvents()
        }
        assertFalse(sut.sendUiState.value.isAmountEditable)
    }

    @Test
    fun `nearby read still decoding does not route after enter manually`() = test {
        val input = stubOnchainAmountScan(amountSats = 10_000u)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        whenever(coreService.decode(input)).doSuspendableAnswer {
            entered.complete(Unit)
            release.await()
            Scanner.OnChain(OnChainInvoice(REGTEST_ADDRESS, 10_000u, null, null, null))
        }

        sut.showSheet(Sheet.Send())
        advanceUntilIdle()
        sut.sendEffect.test {
            sut.setSendEvent(SendEvent.AddressContinue(input, suppressQuickPay = true, isNearbyRead = true))
            advanceUntilIdle()
            assertTrue(entered.isCompleted)
            sut.setSendEvent(SendEvent.EnterManually)
            advanceUntilIdle()
            assertEquals(SendEffect.NavigateToAddress, awaitItem())

            release.complete(Unit)
            advanceUntilIdle()

            expectNoEvents()
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `duplicate nearby read keeps the decoding read cancellable by enter manually`() = test {
        val input = stubOnchainAmountScan(amountSats = 10_000u)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        whenever(coreService.decode(input)).doSuspendableAnswer {
            entered.complete(Unit)
            release.await()
            Scanner.OnChain(OnChainInvoice(REGTEST_ADDRESS, 10_000u, null, null, null))
        }

        sut.showSheet(Sheet.Send())
        advanceUntilIdle()
        sut.sendEffect.test {
            sut.setSendEvent(SendEvent.AddressContinue(input, suppressQuickPay = true, isNearbyRead = true))
            advanceUntilIdle()
            assertTrue(entered.isCompleted)
            sut.setSendEvent(SendEvent.AddressContinue(input, suppressQuickPay = true, isNearbyRead = true))
            advanceUntilIdle()
            sut.setSendEvent(SendEvent.EnterManually)
            advanceUntilIdle()
            assertEquals(SendEffect.NavigateToAddress, awaitItem())

            release.complete(Unit)
            advanceUntilIdle()

            expectNoEvents()
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `nfc read still decoding does not route after enter manually`() = test {
        val input = stubOnchainAmountScan(amountSats = 10_000u)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        whenever(coreService.decode(input)).doSuspendableAnswer {
            entered.complete(Unit)
            release.await()
            Scanner.OnChain(OnChainInvoice(REGTEST_ADDRESS, 10_000u, null, null, null))
        }

        sut.showSheet(Sheet.Send())
        advanceUntilIdle()
        sut.sendEffect.test {
            sut.setSendEvent(SendEvent.AddressContinue(input, isNearbyRead = true))
            advanceUntilIdle()
            assertTrue(entered.isCompleted)
            sut.setSendEvent(SendEvent.EnterManually)
            advanceUntilIdle()
            assertEquals(SendEffect.NavigateToAddress, awaitItem())

            release.complete(Unit)
            advanceUntilIdle()

            expectNoEvents()
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `camera scan still decoding does not route after enter manually`() = test {
        val input = stubOnchainAmountScan(amountSats = 10_000u)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        whenever(coreService.decode(input)).doSuspendableAnswer {
            entered.complete(Unit)
            release.await()
            Scanner.OnChain(OnChainInvoice(REGTEST_ADDRESS, 10_000u, null, null, null))
        }

        sut.showSheet(Sheet.Send())
        advanceUntilIdle()
        sut.sendEffect.test {
            sut.setSendEvent(SendEvent.AddressContinue(input))
            advanceUntilIdle()
            assertTrue(entered.isCompleted)
            sut.setSendEvent(SendEvent.EnterManually)
            advanceUntilIdle()
            assertEquals(SendEffect.NavigateToAddress, awaitItem())

            release.complete(Unit)
            advanceUntilIdle()

            expectNoEvents()
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `duplicate camera scan keeps the decoding scan cancellable by enter manually`() = test {
        val input = stubOnchainAmountScan(amountSats = 10_000u)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        whenever(coreService.decode(input)).doSuspendableAnswer {
            entered.complete(Unit)
            release.await()
            Scanner.OnChain(OnChainInvoice(REGTEST_ADDRESS, 10_000u, null, null, null))
        }

        sut.showSheet(Sheet.Send())
        advanceUntilIdle()
        sut.sendEffect.test {
            sut.setSendEvent(SendEvent.AddressContinue(input))
            advanceUntilIdle()
            assertTrue(entered.isCompleted)
            sut.setSendEvent(SendEvent.AddressContinue(input))
            advanceUntilIdle()
            sut.setSendEvent(SendEvent.EnterManually)
            advanceUntilIdle()
            assertEquals(SendEffect.NavigateToAddress, awaitItem())

            release.complete(Unit)
            advanceUntilIdle()

            expectNoEvents()
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `paste still decoding does not route after enter manually`() = test {
        val input = stubOnchainAmountScan(amountSats = 10_000u)
        stubClipboard(input)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        whenever(coreService.decode(input)).doSuspendableAnswer {
            entered.complete(Unit)
            release.await()
            Scanner.OnChain(OnChainInvoice(REGTEST_ADDRESS, 10_000u, null, null, null))
        }

        sut.showSheet(Sheet.Send())
        advanceUntilIdle()
        sut.sendEffect.test {
            sut.setSendEvent(SendEvent.Paste)
            advanceUntilIdle()
            assertTrue(entered.isCompleted)
            sut.setSendEvent(SendEvent.EnterManually)
            advanceUntilIdle()
            assertEquals(SendEffect.NavigateToAddress, awaitItem())

            release.complete(Unit)
            advanceUntilIdle()

            expectNoEvents()
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `paste still preparing does not reopen send after the sheet closes`() = test {
        val input = stubOnchainAmountScan(amountSats = 10_000u)
        stubClipboard(input)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        whenever { blocktankRepo.refreshInfo() }.doSuspendableAnswer {
            entered.complete(Unit)
            release.await()
            Result.success(Unit)
        }

        sut.showSheet(Sheet.Send())
        advanceUntilIdle()
        sut.setSendEvent(SendEvent.Paste)
        advanceUntilIdle()
        assertTrue(entered.isCompleted)
        sut.hideSheet()
        advanceUntilIdle()

        release.complete(Unit)
        advanceUntilIdle()

        assertNull(sut.currentSheet.value)
        verify(coreService, never()).decode(input)
    }

    @Test
    fun `the same code scanned again after enter manually routes`() = test {
        val input = stubOnchainAmountScan(amountSats = 10_000u)
        val release = CompletableDeferred<Unit>()
        var decodes = 0
        whenever(coreService.decode(input)).doSuspendableAnswer {
            if (decodes++ == 0) release.await()
            Scanner.OnChain(OnChainInvoice(REGTEST_ADDRESS, 10_000u, null, null, null))
        }

        sut.showSheet(Sheet.Send())
        advanceUntilIdle()
        sut.sendEffect.test {
            sut.setSendEvent(SendEvent.AddressContinue(input))
            advanceUntilIdle()
            sut.setSendEvent(SendEvent.EnterManually)
            advanceUntilIdle()
            assertEquals(SendEffect.NavigateToAddress, awaitItem())

            sut.onSendRecipientShown()
            sut.setSendEvent(SendEvent.AddressContinue(input, isRecipientRead = true))
            advanceUntilIdle()
            assertEquals(SendEffect.NavigateToConfirm, awaitItem())

            release.complete(Unit)
            advanceUntilIdle()
            expectNoEvents()
            cancelAndIgnoreRemainingEvents()
        }
        assertEquals(2, decodes)
    }

    @Test
    fun `a paste replacing a camera scan still decoding routes and the replaced scan does not`() = test {
        val scanned = stubOnchainAmountScan(amountSats = 10_000u)
        val pasted = "bitcoin:$REGTEST_ADDRESS?amount=20000"
        stubClipboard(pasted)
        val release = CompletableDeferred<Unit>()
        whenever(coreService.decode(scanned)).doSuspendableAnswer {
            release.await()
            Scanner.OnChain(OnChainInvoice(REGTEST_ADDRESS, 10_000u, null, null, null))
        }
        whenever(coreService.decode(pasted)).thenReturn(
            Scanner.OnChain(OnChainInvoice(REGTEST_ADDRESS, 20_000u, null, null, null)),
        )

        sut.showSheet(Sheet.Send())
        advanceUntilIdle()
        sut.sendEffect.test {
            sut.setSendEvent(SendEvent.AddressContinue(scanned))
            advanceUntilIdle()
            sut.setSendEvent(SendEvent.Paste)
            advanceUntilIdle()
            assertEquals(SendEffect.NavigateToConfirm, awaitItem())

            release.complete(Unit)
            advanceUntilIdle()
            expectNoEvents()
            cancelAndIgnoreRemainingEvents()
        }
        assertEquals(20_000uL, sut.sendUiState.value.amount)
    }

    @Test
    fun `login request from the recipient camera opens its sheet`() = test {
        val lnurl = "lnurl1recipientcameraauth"
        val data = LnurlAuthData(uri = lnurl, tag = "login", k1 = "k1", domain = "example.com")
        // Decoding suspends, as it does on device, so the scan is still running once its handle is kept.
        val decoded = CompletableDeferred<Unit>()
        whenever { coreService.decode(lnurl) }.doSuspendableAnswer {
            decoded.await()
            Scanner.LnurlAuth(data)
        }
        sut.setIsAuthenticated(true)
        advanceUntilIdle()

        sut.showSheet(Sheet.Send())
        advanceUntilIdle()
        sut.setSendEvent(SendEvent.AddressContinue(lnurl))
        advanceUntilIdle()
        decoded.complete(Unit)
        advanceUntilIdle()

        assertEquals(Sheet.LnurlAuth(domain = "example.com", lnurl = lnurl, k1 = "k1"), sut.currentSheet.value)
    }

    @Test
    fun `pasted login request opens its sheet`() = test {
        val lnurl = "lnurl1recipientpasteauth"
        val data = LnurlAuthData(uri = lnurl, tag = "login", k1 = "k1", domain = "example.com")
        stubClipboard(lnurl)
        val decoded = CompletableDeferred<Unit>()
        whenever { coreService.decode(lnurl) }.doSuspendableAnswer {
            decoded.await()
            Scanner.LnurlAuth(data)
        }
        sut.setIsAuthenticated(true)
        advanceUntilIdle()

        sut.showSheet(Sheet.Send())
        advanceUntilIdle()
        sut.setSendEvent(SendEvent.Paste)
        advanceUntilIdle()
        decoded.complete(Unit)
        advanceUntilIdle()

        assertEquals(Sheet.LnurlAuth(domain = "example.com", lnurl = lnurl, k1 = "k1"), sut.currentSheet.value)
    }

    @Test
    fun `a camera frame delivered after enter manually does not route`() = test {
        val input = stubOnchainAmountScan(amountSats = 10_000u)

        sut.showSheet(Sheet.Send())
        advanceUntilIdle()
        sut.onSendRecipientShown()
        sut.sendEffect.test {
            sut.setSendEvent(SendEvent.EnterManually)
            advanceUntilIdle()
            assertEquals(SendEffect.NavigateToAddress, awaitItem())

            sut.setSendEvent(SendEvent.AddressContinue(input, isRecipientRead = true))
            sut.setSendEvent(SendEvent.AddressContinue(input, isNearbyRead = true))
            advanceUntilIdle()

            expectNoEvents()
            cancelAndIgnoreRemainingEvents()
        }
        verify(coreService, never()).decode(input)
    }

    @Test
    fun `a camera frame delivered after send closes does not reopen it`() = test {
        val input = stubOnchainAmountScan(amountSats = 10_000u)

        sut.showSheet(Sheet.Send())
        advanceUntilIdle()
        sut.onSendRecipientShown()
        sut.hideSheet()
        advanceUntilIdle()
        sut.setSendEvent(SendEvent.AddressContinue(input, isRecipientRead = true))
        advanceUntilIdle()

        assertNull(sut.currentSheet.value)
        verify(coreService, never()).decode(input)
    }

    @Test
    fun `the recipient screen reads again once it is shown after enter manually`() = test {
        val input = stubOnchainAmountScan(amountSats = 10_000u)

        sut.showSheet(Sheet.Send())
        advanceUntilIdle()
        sut.sendEffect.test {
            sut.setSendEvent(SendEvent.EnterManually)
            advanceUntilIdle()
            assertEquals(SendEffect.NavigateToAddress, awaitItem())

            sut.onSendRecipientShown()
            sut.setSendEvent(SendEvent.AddressContinue(input, isRecipientRead = true))
            advanceUntilIdle()

            assertEquals(SendEffect.NavigateToConfirm, awaitItem())
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `an address continued after enter manually routes`() = test {
        val input = stubOnchainAmountScan(amountSats = 10_000u)

        sut.showSheet(Sheet.Send())
        advanceUntilIdle()
        sut.sendEffect.test {
            sut.setSendEvent(SendEvent.EnterManually)
            advanceUntilIdle()
            assertEquals(SendEffect.NavigateToAddress, awaitItem())

            sut.setSendEvent(SendEvent.AddressContinue(input))
            advanceUntilIdle()

            assertEquals(SendEffect.NavigateToConfirm, awaitItem())
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `nfc read still preparing does not reopen send after the sheet closes`() = test {
        val input = stubOnchainAmountScan(amountSats = 10_000u)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        whenever { blocktankRepo.refreshInfo() }.doSuspendableAnswer {
            entered.complete(Unit)
            release.await()
            Result.success(Unit)
        }

        sut.showSheet(Sheet.Send())
        advanceUntilIdle()
        sut.setSendEvent(SendEvent.AddressContinue(input, isNearbyRead = true))
        advanceUntilIdle()
        assertTrue(entered.isCompleted)
        sut.hideSheet()
        advanceUntilIdle()

        release.complete(Unit)
        advanceUntilIdle()

        assertNull(sut.currentSheet.value)
        verify(coreService, never()).decode(input)
    }

    @Test
    fun `read from the send scanner still preparing does not reopen send after the sheet closes`() = test {
        val bolt11 = "lnbcrt1nestedscanner"
        enableQuickPay()
        stubLightningScan(bolt11 = bolt11, amountSats = 500u)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        whenever { blocktankRepo.refreshInfo() }.doSuspendableAnswer {
            entered.complete(Unit)
            release.await()
            Result.success(Unit)
        }

        sut.showSheet(Sheet.Send())
        advanceUntilIdle()
        sut.onScanResult(bolt11, routePubkyKeys = true, fromSendScanner = true)
        advanceUntilIdle()
        assertTrue(entered.isCompleted)
        sut.hideSheet()
        advanceUntilIdle()

        release.complete(Unit)
        advanceUntilIdle()

        assertNull(sut.currentSheet.value)
        assertNull(sut.quickPayData.value)
        verify(coreService, never()).decode(bolt11)
    }

    @Test
    fun `a scanned pubky key is routed only once the identity is initialized`() = test {
        enablePaykitUi()
        whenever(pubkyRepo.contacts).thenReturn(MutableStateFlow(emptyList()))
        val initialized = CompletableDeferred<Unit>()
        whenever { pubkyRepo.awaitInitialization() }.doSuspendableAnswer { initialized.await() }

        sut.onScanResult(testPublicKey, routePubkyKeys = true)
        // Within the wait's timeout.
        advanceTimeBy(PubkyService.AUTHORIZATION_TIMEOUT.inWholeMilliseconds / 2)
        verifyBlocking(pubkyRepo) { awaitInitialization() }
        verify(pubkyRepo, never()).contacts

        initialized.complete(Unit)
        advanceUntilIdle()
        verify(pubkyRepo, atLeastOnce()).contacts
    }

    @Test
    fun `a scanned pubky key is dropped when the wallet changes while the identity initializes`() = test {
        enablePaykitUi()
        whenever(pubkyRepo.contacts).thenReturn(MutableStateFlow(emptyList()))
        val initialized = CompletableDeferred<Unit>()
        whenever { pubkyRepo.awaitInitialization() }.doSuspendableAnswer { initialized.await() }

        sut.onScanResult(testPublicKey, routePubkyKeys = true)
        advanceTimeBy(PubkyService.AUTHORIZATION_TIMEOUT.inWholeMilliseconds / 2)
        walletGeneration++
        initialized.complete(Unit)
        advanceUntilIdle()

        verify(pubkyRepo, never()).contacts
    }

    @Test
    fun `a pubky key scanned in a hardware wallet send is refused, not routed`() = test {
        enablePaykitUi()
        whenever(pubkyRepo.contacts).thenReturn(MutableStateFlow(emptyList()))
        sut.showSheet(Sheet.Send(hardwareWalletId = HARDWARE_WALLET_ID))
        advanceUntilIdle()

        sut.mainScreenEffect.test {
            sut.onScanResult(testPublicKey, routePubkyKeys = true)
            advanceUntilIdle()
            expectNoEvents()
        }

        verifyBlocking(pubkyRepo, never()) { awaitInitialization() }
        verify(pubkyRepo, never()).contacts
        verify(toastManager).enqueue(any())
    }

    @Test
    fun `a new pubky key opens adding it as a contact`() = test {
        whenever(pubkyRepo.contacts).thenReturn(MutableStateFlow(emptyList()))

        val route = sut.pubkyKeyRoute(testPublicKey, walletGeneration, isPaykitEnabled = true)

        assertIs<Routes.AddContact>(assertIs<PubkyKeyRoute.Open>(route).route)
    }

    @Test
    fun `the own pubky key opens the profile while the session restore waits`() = test {
        whenever(pubkyRepo.contacts).thenReturn(MutableStateFlow(emptyList()))
        whenever(pubkyRepo.storedIdentityPublicKey()).thenReturn(testPublicKey)

        val route = sut.pubkyKeyRoute(testPublicKey, walletGeneration, isPaykitEnabled = true)

        assertEquals(Routes.Profile, assertIs<PubkyKeyRoute.Open>(route).route)
    }

    @Test
    fun `a pubky key is dropped without a toast when the wallet changes during the identity read`() = test {
        whenever(pubkyRepo.contacts).thenReturn(MutableStateFlow(emptyList()))
        whenever(pubkyRepo.storedIdentityPublicKey()).doSuspendableAnswer {
            walletGeneration++
            null
        }

        val route = sut.pubkyKeyRoute(testPublicKey, walletGeneration, isPaykitEnabled = true)
        advanceUntilIdle()

        assertEquals(PubkyKeyRoute.Dropped, route)
        verify(toastManager, never()).enqueue(any())
    }

    @Test
    fun `login request from the send scanner opens its sheet`() = test {
        val lnurl = "lnurl1sendscannerauth"
        val data = LnurlAuthData(uri = lnurl, tag = "login", k1 = "k1", domain = "example.com")
        // Decoding suspends, as it does on device, so the scan is still running once its handle is kept.
        val decoded = CompletableDeferred<Unit>()
        whenever { coreService.decode(lnurl) }.doSuspendableAnswer {
            decoded.await()
            Scanner.LnurlAuth(data)
        }
        sut.setIsAuthenticated(true)
        advanceUntilIdle()

        sut.showSheet(Sheet.Send())
        advanceUntilIdle()
        sut.onScanResult(lnurl, routePubkyKeys = true, fromSendScanner = true)
        advanceUntilIdle()
        decoded.complete(Unit)
        advanceUntilIdle()

        assertEquals(Sheet.LnurlAuth(domain = "example.com", lnurl = lnurl, k1 = "k1"), sut.currentSheet.value)
    }

    @Test
    fun `second bluetooth read does not replace the first one still preparing`() = test {
        val first = stubOnchainAmountScan(amountSats = 10_000u)
        val second = "bitcoin:$REGTEST_ADDRESS?amount=0.0002"
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        whenever(coreService.decode(first)).doSuspendableAnswer {
            entered.complete(Unit)
            release.await()
            Scanner.OnChain(OnChainInvoice(REGTEST_ADDRESS, 10_000u, null, null, null))
        }

        sut.showSheet(Sheet.Send())
        advanceUntilIdle()
        sut.sendEffect.test {
            sut.setSendEvent(SendEvent.AddressContinue(first, suppressQuickPay = true, isNearbyRead = true))
            advanceUntilIdle()
            assertTrue(entered.isCompleted)
            sut.setSendEvent(SendEvent.AddressContinue(second, suppressQuickPay = true, isNearbyRead = true))
            advanceUntilIdle()

            release.complete(Unit)
            advanceUntilIdle()

            assertEquals(SendEffect.NavigateToConfirm, awaitItem())
            cancelAndIgnoreRemainingEvents()
        }
        assertEquals(10_000uL, sut.sendUiState.value.amount)
        verify(coreService, never()).decode(second)
    }

    @Test
    fun `bluetooth read does not replace a scanned request still preparing`() = test {
        val scanned = stubOnchainAmountScan(amountSats = 10_000u)
        val nearby = "bitcoin:$REGTEST_ADDRESS?amount=0.0002"
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        whenever(coreService.decode(scanned)).doSuspendableAnswer {
            entered.complete(Unit)
            release.await()
            Scanner.OnChain(OnChainInvoice(REGTEST_ADDRESS, 10_000u, null, null, null))
        }

        sut.showSheet(Sheet.Send())
        advanceUntilIdle()
        sut.sendEffect.test {
            sut.setSendEvent(SendEvent.AddressContinue(scanned))
            advanceUntilIdle()
            assertTrue(entered.isCompleted)
            sut.setSendEvent(SendEvent.AddressContinue(nearby, suppressQuickPay = true, isNearbyRead = true))
            advanceUntilIdle()

            release.complete(Unit)
            advanceUntilIdle()

            assertEquals(SendEffect.NavigateToConfirm, awaitItem())
            cancelAndIgnoreRemainingEvents()
        }
        assertEquals(10_000uL, sut.sendUiState.value.amount)
        verify(coreService, never()).decode(nearby)
    }

    @Test
    fun `hardware send sheet onchain address with payable amount estimates its fee and opens confirm`() = test {
        val input = stubOnchainAmountScan(amountSats = 10_000u)
        stubHardwareFunding()
        whenever(hwWalletRepo.estimateFundingMiningFee(any(), any(), any(), any())).thenReturn(Result.success(250uL))

        sut.showSheet(Sheet.Send(hardwareWalletId = HARDWARE_WALLET_ID))
        advanceUntilIdle()
        sut.sendEffect.test {
            sut.setSendEvent(SendEvent.AddressContinue(input))
            advanceUntilIdle()

            assertEquals(SendEffect.NavigateToConfirm, awaitItem())
            cancelAndIgnoreRemainingEvents()
        }
        verify(hwWalletRepo).estimateFundingMiningFee(eq(HARDWARE_WALLET_ID), eq(REGTEST_ADDRESS), eq(10_000uL), any())
        assertEquals(HARDWARE_WALLET_ID, sut.sendUiState.value.hardwareWalletId)
        assertFalse(sut.sendUiState.value.isAmountEditable)
    }

    @Test
    fun `hardware send sheet onchain address stays on the address when its fee estimate fails`() = test {
        val input = stubOnchainAmountScan(amountSats = 10_000u)
        stubHardwareFunding()
        whenever(hwWalletRepo.estimateFundingMiningFee(any(), any(), any(), any()))
            .thenReturn(Result.failure(Exception("fee estimate failed")))

        sut.showSheet(Sheet.Send(hardwareWalletId = HARDWARE_WALLET_ID))
        advanceUntilIdle()
        sut.sendEffect.test {
            sut.setSendEvent(SendEvent.AddressContinue(input))
            advanceUntilIdle()

            expectNoEvents()
        }
        val toasts = argumentCaptor<Toast>()
        verify(toastManager, atLeast(1)).enqueue(toasts.capture())
        assertTrue(toasts.allValues.isNotEmpty())
    }

    @Test
    fun `main scanner onchain scan only a hardware wallet covers opens confirm on it`() = test {
        val input = stubOnchainAmountScan(amountSats = 20_000u)
        balanceState.value = BalanceState(maxSendOnchainSats = 5_000u)
        stubHardwareFunding()
        whenever(hwWalletRepo.estimateFundingMiningFee(any(), any(), any(), any())).thenReturn(Result.success(250uL))

        sut.showScannerSheet()
        sut.onScannerSheetResult(input)
        advanceUntilIdle()

        assertEquals(Sheet.Send(SendRoute.Confirm), sut.currentSheet.value)
        assertEquals(HARDWARE_WALLET_ID, sut.sendUiState.value.hardwareWalletId)
        assertEquals(20_000uL, sut.sendUiState.value.amount)
    }

    @Test
    fun `main scanner onchain scan the hardware balance but not its spendable covers shows insufficient funds`() =
        test {
            val input = stubOnchainAmountScan(amountSats = 9_000u)
            val onchainInfo = mock<IBtInfoOnchain>()
            val btInfo = mock<IBtInfo>()
            whenever(onchainInfo.feeRates).thenReturn(FeeRates(fast = 5u, mid = 3u, slow = 1u))
            whenever(btInfo.onchain).thenReturn(onchainInfo)
            whenever(blocktankRepo.blocktankState).thenReturn(MutableStateFlow(BlocktankState(info = btInfo)))
            balanceState.value = BalanceState(maxSendOnchainSats = 0u)
            hwWallets.value = persistentListOf(hardwareWallet(fundingBalanceSats = 10_000uL))
            whenever(hwWalletRepo.maxSpendableFunding(any(), any(), any())).thenReturn(Result.success(8_000uL))
            whenever(hwWalletRepo.estimateFundingMiningFee(any(), any(), any(), any()))
                .thenReturn(Result.failure(Exception("insufficient funds for amount and fee")))

            sut.showScannerSheet()
            sut.onScannerSheetResult(input)
            advanceUntilIdle()

            assertFalse(sut.currentSheet.value is Sheet.Send)
            verify(hwWalletRepo, atLeast(1)).estimateFundingMiningFee(any(), any(), eq(9_000uL), any())
            val toasts = argumentCaptor<Toast>()
            verify(toastManager, atLeast(1)).enqueue(toasts.capture())
            assertTrue(toasts.allValues.any { it.testTag == "InsufficientSavingsToast" })
        }

    @Test
    fun `speed change keeps a scanned hardware amount that equals the hardware maximum`() = test {
        val input = stubOnchainAmountScan(amountSats = 48_000u)
        stubHardwareFunding()
        whenever(hwWalletRepo.estimateFundingMiningFee(any(), any(), any(), any())).thenReturn(Result.success(250uL))
        sut.showSheet(Sheet.Send(hardwareWalletId = HARDWARE_WALLET_ID))
        advanceUntilIdle()
        sut.setSendEvent(SendEvent.AddressContinue(input))
        advanceUntilIdle()
        assertEquals(48_000uL, sut.sendUiState.value.hardwareAvailableSats)

        whenever { hwWalletRepo.maxSpendableFunding(any(), any(), any()) }.thenReturn(Result.success(46_000uL))
        sut.setTransactionSpeed(TransactionSpeed.Fast)
        advanceUntilIdle()

        assertEquals(46_000uL, sut.sendUiState.value.hardwareAvailableSats)
        assertEquals(48_000uL, sut.sendUiState.value.amount)
    }

    private fun stubHardwareFunding() {
        hwWallets.value = persistentListOf(hardwareWallet(fundingBalanceSats = 50_000uL))
        whenever { hwWalletRepo.maxSpendableFunding(any(), any(), any()) }.thenReturn(Result.success(48_000uL))
    }

    private fun stubClipboard(text: String) {
        val item = mock<ClipData.Item> { on { this.text } doReturn text }
        val clipData = mock<ClipData> { on { getItemAt(0) } doReturn item }
        whenever(clipboardManager.primaryClip).thenReturn(clipData)
    }

    private suspend fun stubOnchainAmountScan(amountSats: ULong): String {
        whenever(coreService.validateBitcoinAddress(REGTEST_ADDRESS)).thenReturn(
            ValidationResult(REGTEST_ADDRESS, NetworkType.REGTEST, AddressType.P2WPKH),
        )
        balanceState.value = BalanceState(maxSendOnchainSats = 100_000u)
        sut.setIsAuthenticated(true)
        val input = "bitcoin:$REGTEST_ADDRESS?amount=$amountSats"
        whenever(coreService.decode(input)).thenReturn(
            Scanner.OnChain(OnChainInvoice(REGTEST_ADDRESS, amountSats, null, null, null)),
        )
        return input
    }

    @Test
    fun `a below minimum bitcoin uri is refused on its amount without waiting for savings`() = test {
        val input = stubOnchainAmountScan(amountSats = 100u)
        balanceState.value = BalanceState(maxSendOnchainSats = 0u)
        whenever(context.getString(R.string.wallet__lnurl_pay__error_min__title)).thenReturn("Amount Too Low")
        whenever(context.getString(R.string.wallet__lnurl_pay__error_min__description)).thenReturn("Minimum: {amount}")
        whenever(formatMoneyValue(547uL)).thenReturn("547")
        sut.showSheet(Sheet.Send())
        advanceUntilIdle()
        clearInvocations(toastManager)

        sut.setSendEvent(SendEvent.AddressContinue(input))
        advanceUntilIdle()

        val toasts = argumentCaptor<Toast>()
        verify(toastManager).enqueue(toasts.capture())
        assertEquals(listOf("AmountTooLowToast"), toasts.allValues.map { it.testTag })
        verify(walletRepo, never()).syncNodeAndWallet()
    }

    @Test
    fun `manual validation cancelled during its savings refresh publishes nothing`() = test {
        val input = stubOnchainAmountScan(amountSats = 30_000u)
        balanceState.value = BalanceState(maxSendOnchainSats = 0u)
        whenever(lightningRepo.lightningState).thenReturn(
            MutableStateFlow(
                LightningState(nodeLifecycleState = NodeLifecycleState.Running, lastSuccessfulSyncAt = 1L),
            ),
        )
        val write = CompletableDeferred<Unit>()
        whenever(walletRepo.syncBalances()).doSuspendableAnswer {
            // As WalletRepo does, the cache write's cancellation is caught
            runCatching { write.await() }
            balanceState.value = BalanceState(maxSendOnchainSats = 79_890u)
            Unit
        }
        runCurrent()

        sut.setSendEvent(SendEvent.AddressChange(input))
        advanceUntilIdle()
        verify(walletRepo).syncBalances()
        sut.setSendEvent(SendEvent.AddressChange(""))
        advanceUntilIdle()

        assertFalse(sut.sendUiState.value.isAddressInputValid)
    }

    @Test
    fun `an address refused by savings cached while the node is down waits for fresh balances`() = test {
        val input = stubOnchainAmountScan(amountSats = 10_000u)
        balanceState.value = BalanceState(maxSendOnchainSats = 0u)
        whenever(walletRepo.syncNodeAndWallet()).doSuspendableAnswer {
            balanceState.value = BalanceState(maxSendOnchainSats = 50_000u)
            Result.success(Unit)
        }
        sut.showSheet(Sheet.Send())
        advanceUntilIdle()
        clearInvocations(toastManager)

        sut.setSendEvent(SendEvent.AddressContinue(input))
        advanceUntilIdle()

        inOrder(lightningRepo, walletRepo) {
            verify(lightningRepo).awaitPendingNodeStart()
            verify(walletRepo).syncNodeAndWallet()
        }
        verify(toastManager, never()).enqueue(check { assertEquals("InsufficientSavingsToast", it.testTag) })
        assertEquals(10_000uL, sut.sendUiState.value.amount)
    }

    @Test
    fun `an address refused by savings a just-started node has not synced waits for fresh balances`() = test {
        val input = stubOnchainAmountScan(amountSats = 30_000u)
        balanceState.value = BalanceState(maxSendOnchainSats = 0u)
        whenever(lightningRepo.lightningState).thenReturn(
            MutableStateFlow(LightningState(nodeLifecycleState = NodeLifecycleState.Running)),
        )
        whenever(walletRepo.syncNodeAndWallet()).doSuspendableAnswer {
            balanceState.value = BalanceState(maxSendOnchainSats = 80_000u)
            Result.success(Unit)
        }
        sut.showSheet(Sheet.Send())
        advanceUntilIdle()
        clearInvocations(toastManager)

        sut.setSendEvent(SendEvent.AddressContinue(input))
        advanceUntilIdle()

        verify(walletRepo).syncNodeAndWallet()
        verify(toastManager, never()).enqueue(check { assertEquals("InsufficientSavingsToast", it.testTag) })
        assertEquals(30_000uL, sut.sendUiState.value.amount)
    }

    @Test
    fun `a savings refusal waits for a sync already running to apply the deposit`() = test {
        val input = stubOnchainAmountScan(amountSats = 30_000u)
        balanceState.value = BalanceState(maxSendOnchainSats = 0u)
        val lightning = MutableStateFlow(
            LightningState(
                nodeLifecycleState = NodeLifecycleState.Running,
                lastSuccessfulSyncAt = 1L,
                isSyncingWallet = true,
            ),
        )
        whenever(lightningRepo.lightningState).thenReturn(lightning)
        whenever(walletRepo.syncBalances()).doSuspendableAnswer {
            if (!lightning.value.isSyncingWallet) balanceState.value = BalanceState(maxSendOnchainSats = 80_000u)
            Unit
        }
        sut.showSheet(Sheet.Send())
        advanceUntilIdle()
        clearInvocations(toastManager)

        sut.setSendEvent(SendEvent.AddressContinue(input))
        advanceUntilIdle()
        verify(toastManager, never()).enqueue(check { assertEquals("InsufficientSavingsToast", it.testTag) })

        lightning.value = lightning.value.copy(isSyncingWallet = false)
        advanceUntilIdle()

        verify(toastManager, never()).enqueue(check { assertEquals("InsufficientSavingsToast", it.testTag) })
        assertEquals(30_000uL, sut.sendUiState.value.amount)
    }

    @Test
    fun `back during the savings wait never fills the review with the abandoned recipient`() = test {
        val first = stubOnchainAmountScan(amountSats = 12_000u)
        sut.showSheet(Sheet.Send())
        advanceUntilIdle()
        sut.setSendEvent(SendEvent.AddressContinue(first))
        advanceUntilIdle()
        assertEquals(12_000uL, sut.sendUiState.value.amount)

        val replacement = "bitcoin:$REGTEST_ADDRESS?amount=0.0012"
        whenever(coreService.decode(replacement)).thenReturn(
            Scanner.OnChain(OnChainInvoice(REGTEST_ADDRESS, 120_000u, null, null, null)),
        )
        val synced = CompletableDeferred<Unit>()
        whenever(walletRepo.syncNodeAndWallet()).doSuspendableAnswer {
            synced.await()
            balanceState.value = BalanceState(maxSendOnchainSats = 200_000u)
            Result.success(Unit)
        }
        sut.setSendEvent(SendEvent.AddressContinue(replacement))
        advanceUntilIdle()
        sut.onAddressBack()
        synced.complete(Unit)
        advanceUntilIdle()

        assertNotEquals(120_000uL, sut.sendUiState.value.amount)
    }

    @Test
    fun `back from manual entry drops the request its continue was preparing`() = test {
        val input = stubOnchainAmountScan(amountSats = 10_000u)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        whenever(coreService.decode(input)).doSuspendableAnswer {
            entered.complete(Unit)
            release.await()
            Scanner.OnChain(OnChainInvoice(REGTEST_ADDRESS, 10_000u, null, null, null))
        }

        sut.showSheet(Sheet.Send())
        advanceUntilIdle()
        sut.sendEffect.test {
            sut.setSendEvent(SendEvent.AddressContinue(input))
            advanceUntilIdle()
            assertTrue(entered.isCompleted)
            sut.onAddressBack()
            release.complete(Unit)
            advanceUntilIdle()

            expectNoEvents()
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `onchain validation mismatch is silent after wallet replacement`() = test {
        val input = "bitcoin:$REGTEST_ADDRESS?amount=0.0001"
        whenever(coreService.decode(input)).thenReturn(
            Scanner.OnChain(OnChainInvoice(REGTEST_ADDRESS, 10_000u, null, null, null)),
        )
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        whenever(coreService.validateBitcoinAddress(REGTEST_ADDRESS)).doSuspendableAnswer {
            entered.complete(Unit)
            release.await()
            ValidationResult(REGTEST_ADDRESS, NetworkType.BITCOIN, AddressType.P2WPKH)
        }
        sut.setIsAuthenticated(true)
        sut.onScanResult(input)
        runCurrent()
        assertTrue(entered.isCompleted)
        val stateBefore = sut.sendUiState.value
        val sheetBefore = sut.currentSheet.value
        clearInvocations(toastManager)
        walletGeneration++

        release.complete(Unit)
        advanceUntilIdle()

        assertEquals(stateBefore, sut.sendUiState.value)
        assertEquals(sheetBefore, sut.currentSheet.value)
        verify(toastManager, never()).enqueue(any())
    }

    @Test
    fun `onchain validation mismatch is silent after recovery begins`() = test {
        val input = "bitcoin:$REGTEST_ADDRESS?amount=0.0001"
        whenever(coreService.decode(input)).thenReturn(
            Scanner.OnChain(OnChainInvoice(REGTEST_ADDRESS, 10_000u, null, null, null)),
        )
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        whenever(coreService.validateBitcoinAddress(REGTEST_ADDRESS)).doSuspendableAnswer {
            entered.complete(Unit)
            release.await()
            ValidationResult(REGTEST_ADDRESS, NetworkType.BITCOIN, AddressType.P2WPKH)
        }
        sut.setIsAuthenticated(true)
        sut.onScanResult(input)
        runCurrent()
        assertTrue(entered.isCompleted)
        val stateBefore = sut.sendUiState.value
        val sheetBefore = sut.currentSheet.value
        clearInvocations(toastManager)
        whenever(keychain.exists(Keychain.Key.PAYKIT_PENDING_BACKUP_RESTORE.name)).thenReturn(true)

        release.complete(Unit)
        advanceUntilIdle()

        assertEquals(stateBefore, sut.sendUiState.value)
        assertEquals(sheetBefore, sut.currentSheet.value)
        verify(toastManager, never()).enqueue(any())
    }

    @Test
    fun `onchain validation failure is silent after wallet replacement`() = test {
        val input = "bitcoin:$REGTEST_ADDRESS?amount=0.0001"
        whenever(coreService.decode(input)).thenReturn(
            Scanner.OnChain(OnChainInvoice(REGTEST_ADDRESS, 10_000u, null, null, null)),
        )
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        whenever(coreService.validateBitcoinAddress(REGTEST_ADDRESS)).doSuspendableAnswer {
            entered.complete(Unit)
            release.await()
            throw IllegalArgumentException("invalid test address")
        }
        sut.setIsAuthenticated(true)
        sut.onScanResult(input)
        runCurrent()
        assertTrue(entered.isCompleted)
        val stateBefore = sut.sendUiState.value
        val sheetBefore = sut.currentSheet.value
        clearInvocations(toastManager)
        walletGeneration++

        release.complete(Unit)
        advanceUntilIdle()

        assertEquals(stateBefore, sut.sendUiState.value)
        assertEquals(sheetBefore, sut.currentSheet.value)
        verify(toastManager, never()).enqueue(any())
    }

    @Test
    fun `onchain validation failure is silent after recovery begins`() = test {
        val input = "bitcoin:$REGTEST_ADDRESS?amount=0.0001"
        whenever(coreService.decode(input)).thenReturn(
            Scanner.OnChain(OnChainInvoice(REGTEST_ADDRESS, 10_000u, null, null, null)),
        )
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        whenever(coreService.validateBitcoinAddress(REGTEST_ADDRESS)).doSuspendableAnswer {
            entered.complete(Unit)
            release.await()
            throw IllegalArgumentException("invalid test address")
        }
        sut.setIsAuthenticated(true)
        sut.onScanResult(input)
        runCurrent()
        assertTrue(entered.isCompleted)
        val stateBefore = sut.sendUiState.value
        val sheetBefore = sut.currentSheet.value
        clearInvocations(toastManager)
        whenever(keychain.exists(Keychain.Key.USDT_PENDING_BACKUP_RESTORE.name)).thenReturn(true)

        release.complete(Unit)
        advanceUntilIdle()

        assertEquals(stateBefore, sut.sendUiState.value)
        assertEquals(sheetBefore, sut.currentSheet.value)
        verify(toastManager, never()).enqueue(any())
    }

    @Test
    fun `onchain native validation cancellation remains cancellation`() = test {
        val input = "bitcoin:$REGTEST_ADDRESS?amount=0.0001"
        whenever(coreService.decode(input)).thenReturn(
            Scanner.OnChain(OnChainInvoice(REGTEST_ADDRESS, 10_000u, null, null, null)),
        )
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        whenever(coreService.validateBitcoinAddress(REGTEST_ADDRESS)).doSuspendableAnswer {
            entered.complete(Unit)
            release.await()
            throw CancellationException("native validation canceled")
        }
        sut.setIsAuthenticated(true)
        sut.onScanResult(input)
        runCurrent()
        assertTrue(entered.isCompleted)
        val stateBefore = sut.sendUiState.value
        val sheetBefore = sut.currentSheet.value
        clearInvocations(toastManager)

        release.complete(Unit)
        advanceUntilIdle()

        assertEquals(stateBefore, sut.sendUiState.value)
        assertEquals(sheetBefore, sut.currentSheet.value)
        verify(toastManager, never()).enqueue(any())
    }

    @Test
    fun `lightning channel wait cannot continue for a replaced wallet`() = test {
        val input = "lnbcrt1heldscan"
        stubLightningScan(bolt11 = input, amountSats = 500u)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        whenever(lightningRepo.waitForUsableChannels()).doSuspendableAnswer {
            entered.complete(Unit)
            release.await()
            Unit
        }
        sut.setIsAuthenticated(true)
        sut.onScanResult(input)
        runCurrent()
        assertTrue(entered.isCompleted)
        val stateBefore = sut.sendUiState.value
        val sheetBefore = sut.currentSheet.value
        clearInvocations(toastManager)
        walletGeneration++

        release.complete(Unit)
        advanceUntilIdle()

        assertEquals(stateBefore, sut.sendUiState.value)
        assertEquals(sheetBefore, sut.currentSheet.value)
        assertNull(sut.quickPayData.value)
        verify(toastManager, never()).enqueue(any())
    }

    @Test
    fun `lightning scan skips the channel wait when spark covers the amount and the node is stopped`() = test {
        val input = "lnbcrt1sparkscan"
        stubLightningScan(bolt11 = input, amountSats = 500u)
        whenever(lightningRepo.canSendWithSpark(500u)).thenReturn(true)
        sut.setIsAuthenticated(true)

        sut.onScanResult(input)
        advanceUntilIdle()

        verify(lightningRepo, never()).waitForUsableChannels()
    }

    @Test
    fun `lightning scan refreshes a running node's channels without waiting when spark covers the amount`() = test {
        val input = "lnbcrt1runningscan"
        stubLightningScan(bolt11 = input, amountSats = 500u)
        whenever(lightningRepo.canSendWithSpark(500u)).thenReturn(true)
        whenever(lightningRepo.lightningState)
            .thenReturn(MutableStateFlow(LightningState(nodeLifecycleState = NodeLifecycleState.Running)))
        sut.setIsAuthenticated(true)

        sut.onScanResult(input)
        advanceUntilIdle()

        verify(lightningRepo).waitForUsableChannels(awaitUsable = false)
    }

    @Test
    fun `lightning scan waits for channels when spark does not cover the amount`() = test {
        val input = "lnbcrt1ldkscan"
        stubLightningScan(bolt11 = input, amountSats = 500u)
        whenever(lightningRepo.canSendWithSpark(500u)).thenReturn(false)
        sut.setIsAuthenticated(true)

        sut.onScanResult(input)
        advanceUntilIdle()

        verify(lightningRepo).waitForUsableChannels()
    }

    @Test
    fun `lightning channel wait cannot continue during required recovery`() = test {
        val input = "lnbcrt1heldscan"
        stubLightningScan(bolt11 = input, amountSats = 500u)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        whenever(lightningRepo.waitForUsableChannels()).doSuspendableAnswer {
            entered.complete(Unit)
            release.await()
            Unit
        }
        sut.setIsAuthenticated(true)
        sut.onScanResult(input)
        runCurrent()
        assertTrue(entered.isCompleted)
        val stateBefore = sut.sendUiState.value
        val sheetBefore = sut.currentSheet.value
        clearInvocations(toastManager)
        whenever(keychain.exists(Keychain.Key.USDT_PENDING_BACKUP_RESTORE.name)).thenReturn(true)

        release.complete(Unit)
        advanceUntilIdle()

        assertEquals(stateBefore, sut.sendUiState.value)
        assertEquals(sheetBefore, sut.currentSheet.value)
        assertNull(sut.quickPayData.value)
        verify(toastManager, never()).enqueue(any())
    }

    @Test
    fun `lightning node identity wait cannot reject a replacement wallet`() = test {
        val input = "lnbcrt1heldscan"
        stubLightningScan(bolt11 = input, amountSats = 500u, payeeNodeId = OWN_NODE_ID.fromHex())
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        whenever(lightningRepo.awaitNodeId()).doSuspendableAnswer {
            entered.complete(Unit)
            release.await()
            OWN_NODE_ID
        }
        sut.setIsAuthenticated(true)
        sut.onScanResult(input)
        runCurrent()
        assertTrue(entered.isCompleted)
        val stateBefore = sut.sendUiState.value
        val sheetBefore = sut.currentSheet.value
        clearInvocations(toastManager)
        walletGeneration++

        release.complete(Unit)
        advanceUntilIdle()

        assertEquals(stateBefore, sut.sendUiState.value)
        assertEquals(sheetBefore, sut.currentSheet.value)
        assertNull(sut.quickPayData.value)
        verify(toastManager, never()).enqueue(any())
    }

    @Test
    fun `QuickPay eligibility wait cannot present payment for a replaced wallet`() = test {
        val input = "lnbcrt1heldscan"
        enableQuickPay()
        stubLightningScan(bolt11 = input, amountSats = 500u)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        whenever(quickPayRepo.canApply(any<ULong>())).doSuspendableAnswer {
            entered.complete(Unit)
            release.await()
            Result.success(true)
        }
        sut.setIsAuthenticated(true)
        sut.onScanResult(input)
        runCurrent()
        assertTrue(entered.isCompleted)
        val stateBefore = sut.sendUiState.value
        val sheetBefore = sut.currentSheet.value
        clearInvocations(toastManager)
        walletGeneration++

        release.complete(Unit)
        advanceUntilIdle()

        assertEquals(stateBefore, sut.sendUiState.value)
        assertEquals(sheetBefore, sut.currentSheet.value)
        assertNull(sut.quickPayData.value)
        verify(toastManager, never()).enqueue(any())
    }

    @Test
    fun `LNURL channel wait cannot present a payment during required recovery`() = test {
        val input = "lnbcrt1heldscan"
        whenever(coreService.decode(input)).thenReturn(
            Scanner.LnurlPay(
                LnurlPayData(input, "https://example.com/callback", 1_000_000uL, 1_000_000uL, "[]", null, false, null)
            )
        )
        whenever(lightningRepo.canSend(1_000uL)).thenReturn(true)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        whenever(lightningRepo.waitForUsableChannels()).doSuspendableAnswer {
            entered.complete(Unit)
            release.await()
            Unit
        }
        sut.setIsAuthenticated(true)
        sut.onScanResult(input)
        runCurrent()
        assertTrue(entered.isCompleted)
        val stateBefore = sut.sendUiState.value
        val sheetBefore = sut.currentSheet.value
        clearInvocations(toastManager)
        whenever(keychain.exists(Keychain.Key.PAYKIT_PENDING_BACKUP_RESTORE.name)).thenReturn(true)

        release.complete(Unit)
        advanceUntilIdle()

        assertEquals(stateBefore, sut.sendUiState.value)
        assertEquals(sheetBefore, sut.currentSheet.value)
        assertNull(sut.quickPayData.value)
        verify(toastManager, never()).enqueue(any())
    }

    @Test
    fun `main scanner lightning scan opens QuickPay when enabled`() = test {
        val bolt11 = "lnbcrt1scannerquickpay"
        enableQuickPay()
        stubLightningScan(bolt11 = bolt11, amountSats = 500u)

        sut.showScannerSheet()
        sut.onScannerSheetResult(bolt11)
        advanceUntilIdle()

        assertEquals(QuickPayData.Bolt11(sats = 500u, bolt11 = bolt11), sut.quickPayData.value?.data)
        assertEquals(SendMethod.LIGHTNING, sut.sendUiState.value.payMethod)
        assertEquals(bolt11, sut.sendUiState.value.decodedInvoice?.bolt11)
        assertEquals(Sheet.Send(SendRoute.QuickPay), sut.currentSheet.value)
    }

    @Test
    fun `lightning scan uses QuickPay when enabled`() = test {
        val bolt11 = "lnbcrt1quickpay"
        enableQuickPay()
        stubLightningScan(bolt11 = bolt11, amountSats = 500u)

        sut.onScanResult(bolt11)
        advanceUntilIdle()

        assertEquals(QuickPayData.Bolt11(sats = 500u, bolt11 = bolt11), sut.quickPayData.value?.data)
        assertEquals(SendMethod.LIGHTNING, sut.sendUiState.value.payMethod)
        assertEquals(bolt11, sut.sendUiState.value.decodedInvoice?.bolt11)
        assertEquals(Sheet.Send(SendRoute.QuickPay), sut.currentSheet.value)
    }

    @Test
    fun `lightning scan of own invoice shows self payment toast without paying`() = test {
        val bolt11 = "lnbcrt1ownquickpay"
        enableQuickPay()
        stubLightningScan(bolt11 = bolt11, amountSats = 500u, payeeNodeId = OWN_NODE_ID.fromHex())
        whenever(lightningRepo.awaitNodeId()).thenReturn(OWN_NODE_ID)
        sut.setIsAuthenticated(true)
        runCurrent()
        clearInvocations(toastManager)

        sut.onScanResult(bolt11)
        advanceUntilIdle()

        val toastCaptor = argumentCaptor<Toast>()
        verify(toastManager).enqueue(toastCaptor.capture())
        assertEquals("SelfPaymentToast", toastCaptor.lastValue.testTag)
        verify(lightningRepo, never()).canSend(any())
        verify(quickPayRepo, never()).canApply(any<ULong>())
        assertNull(sut.quickPayData.value)
        assertNull(sut.sendUiState.value.decodedInvoice)
        assertNull(sut.currentSheet.value)
    }

    @Test
    fun `lightning scan of own spark invoice shows self payment toast without paying`() = test {
        val bolt11 = "lnbcrt1ownsparkquickpay"
        enableQuickPay()
        stubLightningScan(bolt11 = bolt11, amountSats = 500u, payeeNodeId = FOREIGN_NODE_ID.fromHex())
        whenever(lightningRepo.awaitNodeId()).thenReturn(OWN_NODE_ID)
        whenever(lightningRepo.isOwnSparkInvoice(bolt11, "010203")).thenReturn(true)
        sut.setIsAuthenticated(true)
        runCurrent()
        clearInvocations(toastManager)

        sut.onScanResult(bolt11)
        advanceUntilIdle()

        val toastCaptor = argumentCaptor<Toast>()
        verify(toastManager).enqueue(toastCaptor.capture())
        assertEquals("SelfPaymentToast", toastCaptor.lastValue.testTag)
        verify(lightningRepo, never()).canSend(any())
        verify(quickPayRepo, never()).canApply(any<ULong>())
        assertNull(sut.quickPayData.value)
        assertNull(sut.sendUiState.value.decodedInvoice)
        assertNull(sut.currentSheet.value)
    }

    @Test
    fun `unified scan with own spark invoice falls back to onchain`() = test {
        val bolt11 = "lnbcrt1ownsparkunified"
        val uri = "bitcoin:$REGTEST_ADDRESS?amount=0.00001&lightning=$bolt11"
        stubUnifiedScan(uri = uri, bolt11 = bolt11, amountSats = 1_000u, payeeNodeId = FOREIGN_NODE_ID.fromHex())
        whenever(lightningRepo.awaitNodeId()).thenReturn(OWN_NODE_ID)
        whenever(lightningRepo.isOwnSparkInvoice(bolt11, "010203")).thenReturn(true)
        sut.setIsAuthenticated(true)

        sut.onScanResult(uri)
        advanceUntilIdle()

        assertEquals(SendMethod.ONCHAIN, sut.sendUiState.value.payMethod)
        assertNull(sut.sendUiState.value.decodedInvoice)
        assertFalse(sut.sendUiState.value.isUnified)
        verify(lightningRepo, never()).canSend(any())
    }

    @Test
    fun `unified scan with own spark invoice and no savings shows self payment toast`() = test {
        val bolt11 = "lnbcrt1ownsparkunifiednosavings"
        val uri = "bitcoin:$REGTEST_ADDRESS?amount=0.00001&lightning=$bolt11"
        stubUnifiedScan(uri = uri, bolt11 = bolt11, amountSats = 1_000u, payeeNodeId = FOREIGN_NODE_ID.fromHex())
        balanceState.value = BalanceState(maxSendOnchainSats = 0u)
        whenever(lightningRepo.awaitNodeId()).thenReturn(OWN_NODE_ID)
        whenever(lightningRepo.getLastKnownNodeId()).thenReturn(OWN_NODE_ID)
        whenever(lightningRepo.isOwnSparkInvoice(bolt11, "010203")).thenReturn(true)
        sut.setIsAuthenticated(true)
        runCurrent()
        clearInvocations(toastManager)

        sut.onScanResult(uri)
        advanceUntilIdle()

        val toastCaptor = argumentCaptor<Toast>()
        verify(toastManager).enqueue(toastCaptor.capture())
        assertEquals("SelfPaymentToast", toastCaptor.lastValue.testTag)
        verify(lightningRepo, never()).canSend(any())
        assertNull(sut.sendUiState.value.decodedInvoice)
    }

    @Test
    fun `lightning scan of foreign invoice still uses QuickPay`() = test {
        val bolt11 = "lnbcrt1foreignquickpay"
        enableQuickPay()
        stubLightningScan(bolt11 = bolt11, amountSats = 500u, payeeNodeId = FOREIGN_NODE_ID.fromHex())
        whenever(lightningRepo.awaitNodeId()).thenReturn(OWN_NODE_ID)
        sut.setIsAuthenticated(true)

        sut.onScanResult(bolt11)
        advanceUntilIdle()

        assertEquals(QuickPayData.Bolt11(sats = 500u, bolt11 = bolt11), sut.quickPayData.value?.data)
        assertEquals(Sheet.Send(SendRoute.QuickPay), sut.currentSheet.value)
    }

    @Test
    fun `lightning scan waits for starting node id before QuickPay`() = test {
        val bolt11 = "lnbcrt1ownstartingquickpay"
        enableQuickPay()
        stubLightningScan(bolt11 = bolt11, amountSats = 500u, payeeNodeId = OWN_NODE_ID.fromHex())
        whenever(lightningRepo.awaitNodeId()).doSuspendableAnswer {
            delay(5.seconds)
            OWN_NODE_ID
        }
        sut.setIsAuthenticated(true)
        runCurrent()
        clearInvocations(toastManager)

        sut.onScanResult(bolt11)
        runCurrent()

        assertNull(sut.quickPayData.value)
        assertNull(sut.currentSheet.value)

        advanceUntilIdle()

        val toastCaptor = argumentCaptor<Toast>()
        verify(toastManager, atLeastOnce()).enqueue(toastCaptor.capture())
        assertEquals("SelfPaymentToast", toastCaptor.lastValue.testTag)
        verify(quickPayRepo, never()).canApply(any<ULong>())
        assertNull(sut.quickPayData.value)
        assertNull(sut.currentSheet.value)
    }

    @Test
    fun `lightning scan waits for starting node id before confirm`() = test {
        val bolt11 = "lnbcrt1ownstartingconfirm"
        stubLightningScan(bolt11 = bolt11, amountSats = 500u, payeeNodeId = OWN_NODE_ID.fromHex())
        whenever(lightningRepo.awaitNodeId()).doSuspendableAnswer {
            delay(5.seconds)
            OWN_NODE_ID
        }
        sut.setIsAuthenticated(true)
        runCurrent()
        clearInvocations(toastManager)

        sut.onScanResult(bolt11)
        advanceUntilIdle()

        val toastCaptor = argumentCaptor<Toast>()
        verify(toastManager, atLeastOnce()).enqueue(toastCaptor.capture())
        assertEquals("SelfPaymentToast", toastCaptor.lastValue.testTag)
        verify(lightningRepo, never()).waitForUsableChannels()
        verify(lightningRepo, never()).canSend(any())
        assertNull(sut.sendUiState.value.decodedInvoice)
        assertNull(sut.currentSheet.value)
    }

    @Test
    fun `lightning scan is not blocked when node id is unavailable`() = test {
        val bolt11 = "lnbcrt1ownnodestopped"
        stubLightningScan(bolt11 = bolt11, amountSats = 500u, payeeNodeId = OWN_NODE_ID.fromHex())
        whenever(lightningRepo.awaitNodeId()).thenReturn(null)
        sut.setIsAuthenticated(true)

        sut.onScanResult(bolt11)
        advanceUntilIdle()

        assertEquals(SendMethod.LIGHTNING, sut.sendUiState.value.payMethod)
        assertEquals(bolt11, sut.sendUiState.value.decodedInvoice?.bolt11)
        assertEquals(Sheet.Send(SendRoute.Confirm), sut.currentSheet.value)
    }

    @Test
    fun `unified scan with own lightning invoice falls back to onchain`() = test {
        val bolt11 = "lnbcrt1ownunified"
        val uri = "bitcoin:$REGTEST_ADDRESS?amount=0.00001&lightning=$bolt11"
        stubUnifiedScan(uri = uri, bolt11 = bolt11, amountSats = 1_000u, payeeNodeId = OWN_NODE_ID.fromHex())
        whenever(lightningRepo.awaitNodeId()).thenReturn(OWN_NODE_ID)
        sut.setIsAuthenticated(true)

        sut.onScanResult(uri)
        advanceUntilIdle()

        assertEquals(SendMethod.ONCHAIN, sut.sendUiState.value.payMethod)
        assertNull(sut.sendUiState.value.decodedInvoice)
        assertFalse(sut.sendUiState.value.isUnified)
        verify(lightningRepo, never()).canSend(any())
    }

    @Test
    fun `unified scan with own lightning invoice and no savings shows self payment toast`() = test {
        val bolt11 = "lnbcrt1ownunifiednosavings"
        val uri = "bitcoin:$REGTEST_ADDRESS?amount=0.00001&lightning=$bolt11"
        stubUnifiedScan(uri = uri, bolt11 = bolt11, amountSats = 1_000u, payeeNodeId = OWN_NODE_ID.fromHex())
        balanceState.value = BalanceState(maxSendOnchainSats = 0u)
        whenever(lightningRepo.awaitNodeId()).thenReturn(OWN_NODE_ID)
        whenever(lightningRepo.getLastKnownNodeId()).thenReturn(OWN_NODE_ID)
        sut.setIsAuthenticated(true)
        runCurrent()
        clearInvocations(toastManager)

        sut.onScanResult(uri)
        advanceUntilIdle()

        val toastCaptor = argumentCaptor<Toast>()
        verify(toastManager).enqueue(toastCaptor.capture())
        assertEquals("SelfPaymentToast", toastCaptor.lastValue.testTag)
        verify(lightningRepo, never()).canSend(any())
        assertNull(sut.sendUiState.value.decodedInvoice)
    }

    @Test
    fun `unified fallback reads savings published during its lightning wait`() = test {
        val bolt11 = "lnbcrt1foreignunifiedfreshsavings"
        val uri = "bitcoin:$REGTEST_ADDRESS?amount=0.009&lightning=$bolt11"
        stubUnifiedScan(uri = uri, bolt11 = bolt11, amountSats = 900_000u, payeeNodeId = FOREIGN_NODE_ID.fromHex())
        balanceState.value = BalanceState(maxSendOnchainSats = 799_821u)
        whenever(lightningRepo.awaitNodeId()).thenReturn(OWN_NODE_ID)
        whenever(lightningRepo.getLastKnownNodeId()).thenReturn(OWN_NODE_ID)
        whenever(lightningRepo.canSend(any())).thenReturn(false)
        whenever(lightningRepo.lightningState).thenReturn(
            MutableStateFlow(
                LightningState(nodeLifecycleState = NodeLifecycleState.Running, lastSuccessfulSyncAt = 1L),
            ),
        )
        whenever(lightningRepo.waitForUsableChannels(any())).doSuspendableAnswer {
            balanceState.value = BalanceState(maxSendOnchainSats = 1_099_753u)
            Unit
        }
        sut.setIsAuthenticated(true)
        runCurrent()
        clearInvocations(toastManager)

        sut.onScanResult(uri)
        advanceUntilIdle()

        verify(toastManager, never()).enqueue(check { assertEquals("InsufficientSavingsToast", it.testTag) })
        assertEquals(900_000uL, sut.sendUiState.value.amount)
    }

    @Test
    fun `a refusal after the node synced derives savings the sync has not yet published`() = test {
        val input = stubOnchainAmountScan(amountSats = 30_000u)
        balanceState.value = BalanceState(maxSendOnchainSats = 0u)
        whenever(lightningRepo.lightningState).thenReturn(
            MutableStateFlow(
                LightningState(nodeLifecycleState = NodeLifecycleState.Running, lastSuccessfulSyncAt = 1L),
            ),
        )
        whenever(walletRepo.syncBalances()).doSuspendableAnswer {
            balanceState.value = BalanceState(maxSendOnchainSats = 79_890u)
            Unit
        }
        sut.showSheet(Sheet.Send())
        advanceUntilIdle()
        clearInvocations(toastManager)

        sut.setSendEvent(SendEvent.AddressContinue(input))
        advanceUntilIdle()

        verify(toastManager, never()).enqueue(check { assertEquals("InsufficientSavingsToast", it.testTag) })
        assertEquals(30_000uL, sut.sendUiState.value.amount)
    }

    @Test
    fun `unified scan with foreign lightning invoice and no savings keeps insufficient savings toast`() = test {
        val bolt11 = "lnbcrt1foreignunifiednosavings"
        val uri = "bitcoin:$REGTEST_ADDRESS?amount=0.00001&lightning=$bolt11"
        stubUnifiedScan(uri = uri, bolt11 = bolt11, amountSats = 1_000u, payeeNodeId = FOREIGN_NODE_ID.fromHex())
        balanceState.value = BalanceState(maxSendOnchainSats = 0u)
        whenever(lightningRepo.awaitNodeId()).thenReturn(OWN_NODE_ID)
        whenever(lightningRepo.getLastKnownNodeId()).thenReturn(OWN_NODE_ID)
        whenever(lightningRepo.canSend(any())).thenReturn(false)
        whenever(lightningRepo.lightningState)
            .thenReturn(MutableStateFlow(LightningState(nodeLifecycleState = NodeLifecycleState.Running)))
        sut.setIsAuthenticated(true)
        runCurrent()
        clearInvocations(toastManager)

        sut.onScanResult(uri)
        advanceUntilIdle()

        val toastCaptor = argumentCaptor<Toast>()
        verify(toastManager).enqueue(toastCaptor.capture())
        assertEquals("InsufficientSavingsToast", toastCaptor.lastValue.testTag)
    }

    @Test
    fun `manual bip21 with bitcoin text delegates to core and stays valid`() = test {
        val uri = "bitcoin:$REGTEST_ADDRESS?amount=0.000035&message=bitcoin:donation"
        stubBip21Scan(uri)

        sut.setSendEvent(SendEvent.AddressChange(uri))
        advanceUntilIdle()

        verify(coreService).decode(uri)
        assertTrue(sut.sendUiState.value.isAddressInputValid)
        assertTrue(sut.canDecodeClipboard(uri))
    }

    @Test
    fun `manual bip21 rejected by core stays invalid`() = test {
        val uri = "bitcoin:$REGTEST_ADDRESS?amount=0.000035&amount=0.00005"
        whenever(coreService.decode(uri)).doSuspendableAnswer { throw AppError("Invalid payment URI") }
        clearInvocations(toastManager)

        sut.setSendEvent(SendEvent.AddressChange(uri))
        advanceUntilIdle()

        verify(coreService).decode(uri)
        assertFalse(sut.sendUiState.value.isAddressInputValid)
        verify(toastManager).enqueue(check { assertEquals("InvalidAddressToast", it.testTag) })
    }

    @Test
    fun `scanned bip21 with bitcoin text reaches send state`() = test {
        val uri = "bitcoin:$REGTEST_ADDRESS?amount=0.000035&message=bitcoin:donation"
        stubBip21Scan(uri)
        sut.setIsAuthenticated(true)

        sut.onScanResult(uri)
        advanceUntilIdle()

        verify(coreService).decode(uri)
        assertEquals(REGTEST_ADDRESS, sut.sendUiState.value.address)
        assertEquals(uri, sut.sendUiState.value.addressInput)
        assertEquals(3500uL, sut.sendUiState.value.amount)
    }

    @Test
    fun `scanned concatenated bip21 rejected by core clears previous payment`() = test {
        val first = "bitcoin:$REGTEST_ADDRESS?amount=0.000035&message=Bitkit"
        val uri = first + "bitcoin:$REGTEST_ADDRESS?amount=0.00005&message=Bitkit"
        whenever(coreService.decode(uri)).doSuspendableAnswer { throw AppError("Invalid payment URI") }
        setSendState(SendUiState(address = REGTEST_ADDRESS, amount = 3500uL))
        sut.setIsAuthenticated(true)

        sut.onScanResult(uri)
        advanceUntilIdle()

        verify(coreService).decode(uri)
        assertEquals("", sut.sendUiState.value.address)
        assertEquals(0uL, sut.sendUiState.value.amount)
        assertNull(sut.currentSheet.value)
    }

    @Test
    fun `manual input reads the node's savings when the published balance still refuses it`() = test {
        val input = stubOnchainAmountScan(amountSats = 30_000u)
        balanceState.value = BalanceState(maxSendOnchainSats = 0u)
        whenever(lightningRepo.lightningState).thenReturn(
            MutableStateFlow(
                LightningState(nodeLifecycleState = NodeLifecycleState.Running, lastSuccessfulSyncAt = 1L),
            ),
        )
        whenever(walletRepo.syncBalances()).doSuspendableAnswer {
            balanceState.value = BalanceState(maxSendOnchainSats = 79_890u)
            Unit
        }
        runCurrent()
        clearInvocations(toastManager)

        sut.setSendEvent(SendEvent.AddressChange(input))
        advanceUntilIdle()

        verify(toastManager, never()).enqueue(check { assertEquals("InsufficientSavingsToast", it.testTag) })
        assertTrue(sut.sendUiState.value.isAddressInputValid)
    }

    @Test
    fun `manual input of unified own lightning invoice with no savings shows self payment toast`() = test {
        val bolt11 = "lnbcrt1ownunifiedmanual"
        val uri = "bitcoin:$REGTEST_ADDRESS?amount=0.00001&lightning=$bolt11"
        stubUnifiedScan(uri = uri, bolt11 = bolt11, amountSats = 1_000u, payeeNodeId = OWN_NODE_ID.fromHex())
        balanceState.value = BalanceState(maxSendOnchainSats = 0u)
        whenever(lightningRepo.awaitNodeId()).thenReturn(OWN_NODE_ID)
        whenever(lightningRepo.getLastKnownNodeId()).thenReturn(OWN_NODE_ID)
        runCurrent()
        clearInvocations(toastManager)

        sut.setSendEvent(SendEvent.AddressChange(uri))
        advanceUntilIdle()

        val toastCaptor = argumentCaptor<Toast>()
        verify(toastManager).enqueue(toastCaptor.capture())
        assertEquals("SelfPaymentToast", toastCaptor.lastValue.testTag)
        assertFalse(sut.sendUiState.value.isAddressInputValid)
    }

    @Test
    fun `unified scan with foreign lightning invoice keeps lightning`() = test {
        val bolt11 = "lnbcrt1foreignunified"
        val uri = "bitcoin:$REGTEST_ADDRESS?amount=0.00001&lightning=$bolt11"
        stubUnifiedScan(uri = uri, bolt11 = bolt11, amountSats = 1_000u, payeeNodeId = FOREIGN_NODE_ID.fromHex())
        whenever(lightningRepo.awaitNodeId()).thenReturn(OWN_NODE_ID)
        whenever(lightningRepo.estimateRoutingFees(bolt11)).thenReturn(Result.success(1uL))
        sut.setIsAuthenticated(true)

        sut.onScanResult(uri)
        advanceUntilIdle()

        assertEquals(SendMethod.LIGHTNING, sut.sendUiState.value.payMethod)
        assertEquals(bolt11, sut.sendUiState.value.decodedInvoice?.bolt11)
        assertTrue(sut.sendUiState.value.isUnified)
    }

    @Test
    fun `unified scan offers only savings when spending cannot pay`() = test {
        val bolt11 = "lnbcrt1spendingempty"
        val uri = "bitcoin:$REGTEST_ADDRESS?amount=0.00001&lightning=$bolt11"
        stubUnifiedScan(uri = uri, bolt11 = bolt11, amountSats = 1_000u, payeeNodeId = FOREIGN_NODE_ID.fromHex())
        whenever(lightningRepo.awaitNodeId()).thenReturn(OWN_NODE_ID)
        whenever(lightningRepo.canSend(any())).thenReturn(false)
        whenever(lightningRepo.lightningState)
            .thenReturn(MutableStateFlow(LightningState(nodeLifecycleState = NodeLifecycleState.Running)))
        sut.setIsAuthenticated(true)

        sut.onScanResult(uri)
        advanceUntilIdle()

        assertEquals(SendMethod.ONCHAIN, sut.sendUiState.value.payMethod)
        assertNull(sut.sendUiState.value.decodedInvoice)
        assertFalse(sut.sendUiState.value.isUnified)
        assertFalse(sut.sendUiState.value.canSwitchFundingSource)
    }

    @Test
    fun `manual input of own lightning invoice shows self payment toast`() = test {
        val bolt11 = "lnbcrt1ownmanual"
        stubLightningScan(bolt11 = bolt11, amountSats = 500u, payeeNodeId = OWN_NODE_ID.fromHex())
        whenever(lightningRepo.awaitNodeId()).thenReturn(OWN_NODE_ID)
        runCurrent()
        clearInvocations(toastManager)

        sut.setSendEvent(SendEvent.AddressChange(bolt11))
        advanceUntilIdle()

        val toastCaptor = argumentCaptor<Toast>()
        verify(toastManager).enqueue(toastCaptor.capture())
        assertEquals("SelfPaymentToast", toastCaptor.lastValue.testTag)
        assertFalse(sut.sendUiState.value.isAddressInputValid)
        verify(lightningRepo, never()).canSend(any())
    }

    @Test
    fun `a send sheet built anew keeps its QuickPay, and one opened again starts an empty send`() = test {
        val bolt11 = "lnbcrt1quickpayrebuilt"
        enableQuickPay()
        stubLightningScan(bolt11 = bolt11, amountSats = 500u)
        sut.showSheet(Sheet.Send())
        advanceUntilIdle()
        assertTrue(sut.beginSend(hardwareWalletId = null))
        sut.onScanResult(bolt11)
        advanceUntilIdle()
        val request = assertNotNull(sut.quickPayData.value)
        val shown = sut.sendUiState.value

        assertTrue(sut.beginSend(hardwareWalletId = null))
        assertEquals(request, sut.quickPayData.value)
        assertEquals(shown, sut.sendUiState.value)

        sut.showSheet(Sheet.Send())
        advanceUntilIdle()
        assertTrue(sut.beginSend(hardwareWalletId = null))
        assertNull(sut.quickPayData.value)
        assertNull(sut.sendUiState.value.decodedInvoice)
    }

    @Test
    fun `a send sheet that closed starts an empty send when it is opened again`() = test {
        val sheet = Sheet.Send()
        sut.showSheet(sheet)
        advanceUntilIdle()
        assertTrue(sut.beginSend(hardwareWalletId = null))
        setSendState(SendUiState(amount = 1_000u))

        sut.hideSheet()
        sut.showSheet(sheet)
        advanceUntilIdle()

        assertTrue(sut.beginSend(hardwareWalletId = null))
        assertEquals(0uL, sut.sendUiState.value.amount)
    }

    @Test
    fun `trying a failed QuickPay again makes it a new request for the same payment, and only once`() = test {
        val bolt11 = "lnbcrt1quickpayagain"
        enableQuickPay()
        stubLightningScan(bolt11 = bolt11, amountSats = 500u)
        sut.onScanResult(bolt11)
        advanceUntilIdle()
        val failed = assertNotNull(sut.quickPayData.value)

        assertTrue(sut.retryQuickPay(failed.id))

        val retried = assertNotNull(sut.quickPayData.value)
        assertNotEquals(failed.id, retried.id)
        assertEquals(failed, retried.copy(id = failed.id))

        assertFalse(sut.retryQuickPay(failed.id))
        assertEquals(retried, sut.quickPayData.value)
    }

    @Test
    fun `hiding send sheet clears quickPayData`() = test {
        val bolt11 = "lnbcrt1quickpayhide"
        enableQuickPay()
        stubLightningScan(bolt11 = bolt11, amountSats = 500u)

        sut.onScanResult(bolt11)
        advanceUntilIdle()
        sut.hideSheet()

        assertNull(sut.quickPayData.value)
    }

    @Test
    fun `lightning scan uses QuickPay when PIN is required for payments under daily cap`() = test {
        val bolt11 = "lnbcrt1quickpaypin"
        enableQuickPay()
        settingsData.value = settingsData.value.copy(
            isPinEnabled = true,
            isPinForPaymentsEnabled = true,
        )
        stubLightningScan(bolt11 = bolt11, amountSats = 500u)
        sut.setIsAuthenticated(true)

        sut.onScanResult(bolt11)
        advanceUntilIdle()

        assertEquals(QuickPayData.Bolt11(sats = 500u, bolt11 = bolt11), sut.quickPayData.value?.data)
        assertEquals(Sheet.Send(SendRoute.QuickPay), sut.currentSheet.value)
    }

    @Test
    fun `lightning scan uses QuickPay when PIN is on without PIN for payments`() = test {
        val bolt11 = "lnbcrt1quickpayunlocked"
        enableQuickPay()
        settingsData.value = settingsData.value.copy(isPinEnabled = true)
        stubLightningScan(bolt11 = bolt11, amountSats = 500u)
        sut.setIsAuthenticated(true)

        sut.onScanResult(bolt11)
        advanceUntilIdle()

        assertEquals(QuickPayData.Bolt11(sats = 500u, bolt11 = bolt11), sut.quickPayData.value?.data)
        assertEquals(Sheet.Send(SendRoute.QuickPay), sut.currentSheet.value)
    }

    @Test
    fun `lightning scan skips QuickPay when daily spend cap is exceeded`() = test {
        val bolt11 = "lnbcrt1quickpaycap"
        enableQuickPay(canApply = false)
        stubLightningScan(bolt11 = bolt11, amountSats = 500u)
        sut.setIsAuthenticated(true)

        sut.onScanResult(bolt11)
        advanceUntilIdle()

        assertNull(sut.quickPayData.value)
        assertEquals(Sheet.Send(SendRoute.Confirm), sut.currentSheet.value)
    }

    @Test
    fun `a scan while the node starts waits for the channels when Spark covers less than the amount`() = test {
        val bolt11 = "lnbcrt1quickpaysparkshort"
        enableQuickPay()
        stubLightningScan(bolt11 = bolt11, amountSats = 500u)
        whenever(lightningRepo.canSendWithSpark(500u)).thenReturn(false)
        val nodeState = MutableStateFlow(LightningState(nodeLifecycleState = NodeLifecycleState.Starting))
        whenever(lightningRepo.lightningState).thenReturn(nodeState)
        var canSend = false
        whenever(lightningRepo.canSend(500uL)).thenAnswer { canSend }
        var isQuickPaySetBeforeWait = false
        whenever(lightningRepo.waitForUsableChannels()).thenAnswer {
            isQuickPaySetBeforeWait = sut.quickPayData.value != null
            nodeState.value = LightningState(nodeLifecycleState = NodeLifecycleState.Running)
            canSend = true
            Unit
        }

        sut.onScanResult(bolt11)
        advanceUntilIdle()

        verify(lightningRepo).waitForUsableChannels()
        assertFalse(isQuickPaySetBeforeWait)
        assertEquals(QuickPayData.Bolt11(sats = 500u, bolt11 = bolt11), sut.quickPayData.value?.data)
    }

    @Test
    fun `an invoice opened before spark is ready goes on once spark alone can pay it`() = test {
        val bolt11 = "lnbcrt1sparkaloneinvoice"
        stubStartingNode(bolt11, isFirstRun = false)
        sut.setIsAuthenticated(true)
        sut.onScanResult(bolt11)
        advanceTimeBy(1.seconds)
        assertNull(sut.currentSheet.value)
        assertTrue(sut.isSendWaitingForNode.value)

        whenever(lightningRepo.canSend(any())).thenReturn(true)
        whenever(lightningRepo.canSendWithSpark(any())).thenReturn(true)
        isSparkAloneReady.value = true
        advanceTimeBy(1.seconds)

        assertEquals(SendRoute.Confirm, assertIs<Sheet.Send>(sut.currentSheet.value).route)
        assertFalse(sut.isSendWaitingForNode.value)
        verify(lightningRepo, atLeastOnce()).canPayWithSparkAlone(2_000u)
    }

    @Test
    fun `an own spark invoice is refused once spark connects during the wait, before QuickPay`() = test {
        enableQuickPay()
        sut.setIsAuthenticated(true)
        for (isUnified in listOf(false, true)) {
            val bolt11 = "lnbcrt1ownsparkwait$isUnified"
            val uri = "bitcoin:$REGTEST_ADDRESS?amount=0.00002&lightning=$bolt11"
            stubUnifiedScan(uri = uri, bolt11 = bolt11, amountSats = 2_000u, payeeNodeId = FOREIGN_NODE_ID.fromHex())
            val nodeStarted = stubStartingNode(bolt11)
            whenever(lightningRepo.canSend(any())).thenAnswer { isSparkAloneReady.value }
            // Its Spark address tells it, which only a connected Spark can read.
            whenever(lightningRepo.isOwnSparkInvoice(bolt11, "010203")).thenAnswer { isSparkAloneReady.value }
            isSparkAloneReady.value = false
            val told = toldByToasts()

            sut.onScanResult(if (isUnified) uri else bolt11)
            advanceTimeBy(1.seconds)
            assertTrue(sut.isSendWaitingForNode.value, "Unified: $isUnified")
            isSparkAloneReady.value = true
            advanceTimeBy(1.seconds)

            assertFalse(sut.isSendWaitingForNode.value, "Unified: $isUnified")
            assertNull(sut.quickPayData.value, "Unified: $isUnified")
            assertNull(sut.sendUiState.value.decodedInvoice, "Unified: $isUnified")
            assertEquals(if (isUnified) emptyList() else listOf("SelfPaymentToast"), told)
            assertEquals(if (isUnified) REGTEST_ADDRESS else "", sut.sendUiState.value.address)
            nodeStarted.complete(Unit)
            advanceUntilIdle()
        }
    }

    @Test
    fun `an invoice waits for the node in a wallet that may have a channel, also as spark covers it`() = test {
        val bolt11 = "lnbcrt1sparkandchannel"
        val nodeStarted = stubStartingNode(bolt11, isFirstRun = false)
        val spark = MutableStateFlow(0)
        doReturn(spark.map {}).whenever(lightningRepo).sparkAloneChanges
        sut.setIsAuthenticated(true)
        sut.onScanResult(bolt11)
        advanceTimeBy(1.seconds)

        whenever(lightningRepo.canSend(any())).thenReturn(true)
        whenever(lightningRepo.canSendWithSpark(any())).thenReturn(true)
        spark.value = 1
        advanceTimeBy(1.minutes)
        assertNull(sut.currentSheet.value)

        nodeStarted.complete(Unit)
        advanceUntilIdle()
        assertEquals(SendRoute.Confirm, assertIs<Sheet.Send>(sut.currentSheet.value).route)
    }

    @Test
    fun `right after launch QuickPay waits for channels nobody knows of yet, also as spark covers it`() = test {
        enableQuickPay()
        whenever(lightningRepo.canSendWithSpark(any())).thenReturn(true)
        sut.setIsAuthenticated(true)
        for (isUnified in listOf(false, true)) {
            val bolt11 = "lnbcrt1firstrun$isUnified"
            val uri = "bitcoin:$REGTEST_ADDRESS?amount=0.00002&lightning=$bolt11"
            stubUnifiedScan(uri = uri, bolt11 = bolt11, amountSats = 2_000u, payeeNodeId = FOREIGN_NODE_ID.fromHex())
            val nodeStarted = stubStartingNode(bolt11)
            whenever(lightningRepo.canSend(any())).thenReturn(true)
            clearInvocations(lightningRepo)

            sut.onScanResult(if (isUnified) uri else bolt11)
            advanceTimeBy(10.seconds)
            assertTrue(sut.isSendWaitingForNode.value, "Unified: $isUnified")
            assertNull(sut.quickPayData.value, "Unified: $isUnified")

            nodeStarted.complete(Unit)
            advanceUntilIdle()
            assertFalse(sut.isSendWaitingForNode.value, "Unified: $isUnified")
            assertEquals(QuickPayData.Bolt11(sats = 2_000u, bolt11 = bolt11), sut.quickPayData.value?.data)
            // The channels are read before the payment chooses between them and Spark.
            verify(lightningRepo, atLeastOnce()).waitForUsableChannels(awaitUsable = false)
            sut.hideSheet()
            sut.resetQuickPay()
        }
    }

    @Test
    fun `right after launch QuickPay doesn't wait in a wallet known to have no channel`() = test {
        enableQuickPay()
        whenever(lightningRepo.canSendWithSpark(any())).thenReturn(true)
        sut.setIsAuthenticated(true)
        for (isReadyLater in listOf(false, true)) {
            val bolt11 = "lnbcrt1firstrunalone$isReadyLater"
            stubStartingNode(bolt11)
            whenever(lightningRepo.canSend(any())).thenReturn(true)
            isSparkAloneReady.value = !isReadyLater

            sut.onScanResult(bolt11)
            advanceTimeBy(1.seconds)
            assertEquals(isReadyLater, sut.isSendWaitingForNode.value)
            isSparkAloneReady.value = true
            advanceTimeBy(1.seconds)

            assertEquals(QuickPayData.Bolt11(sats = 2_000u, bolt11 = bolt11), sut.quickPayData.value?.data)
            sut.hideSheet()
            sut.resetQuickPay()
        }
    }

    @Test
    fun `lightning scan skips QuickPay for an amount spending cannot send`() = test {
        val bolt11 = "lnbcrt1quickpayshort"
        enableQuickPay()
        stubLightningScan(bolt11 = bolt11, amountSats = 25_000u)
        whenever(lightningRepo.canSend(25_000uL)).thenReturn(false)
        whenever(formatMoneyValue(any())).thenReturn("1,387 sats")
        sut.setIsAuthenticated(true)
        runCurrent()
        clearInvocations(toastManager)

        sut.onScanResult(bolt11)
        advanceUntilIdle()

        val toastCaptor = argumentCaptor<Toast>()
        verify(toastManager).enqueue(toastCaptor.capture())
        assertEquals("InsufficientSpendingToast", toastCaptor.lastValue.testTag)
        verify(quickPayRepo, never()).canApply(any<ULong>())
        assertNull(sut.quickPayData.value)
    }

    @Test
    fun `lightning scan reopens an open QuickPay payment that spending can no longer cover`() = test {
        val bolt11 = "lnbcrt1quickpayopenshort"
        enableQuickPay()
        whenever { quickPayRepo.hasOpen(any()) }.thenReturn(true)
        stubLightningScan(bolt11 = bolt11, amountSats = 500u)
        whenever(lightningRepo.canSend(500uL)).thenReturn(false)
        sut.setIsAuthenticated(true)

        sut.onScanResult(bolt11)
        advanceUntilIdle()

        assertEquals(QuickPayData.Bolt11(sats = 500u, bolt11 = bolt11), sut.quickPayData.value?.data)
        assertEquals(Sheet.Send(SendRoute.QuickPay), sut.currentSheet.value)
    }

    @Test
    fun `a rescan of an open QuickPay payment replays it without waiting for the node`() = test {
        val bolt11 = "lnbcrt1quickpayopennowait"
        enableQuickPay()
        whenever { quickPayRepo.hasOpen(any()) }.thenReturn(true)
        stubLightningScan(bolt11 = bolt11, amountSats = 500u)
        whenever(lightningRepo.canSend(500uL)).thenReturn(false)
        sut.setIsAuthenticated(true)

        sut.onScanResult(bolt11)
        advanceUntilIdle()

        assertEquals(true, sut.quickPayData.value?.replaysOpenPayment)
        assertEquals(Sheet.Send(SendRoute.QuickPay), sut.currentSheet.value)
        verify(lightningRepo, never()).awaitPendingNodeStart()
        verify(lightningRepo, never()).waitForUsableChannels(any())
        // On a cold start the node id is not known yet; the own-invoice check that waits for it is skipped
        verify(lightningRepo, never()).awaitNodeId()
    }

    @Test
    fun `a rescan whose QuickPay payment ends during the scan never starts a new payment`() = test {
        val bolt11 = "lnbcrt1quickpayends"
        enableQuickPay()
        whenever { quickPayRepo.hasOpen(any()) }.thenReturn(true, false)
        stubLightningScan(bolt11 = bolt11, amountSats = 500u)
        sut.setIsAuthenticated(true)

        sut.onScanResult(bolt11)
        advanceUntilIdle()

        assertEquals(true, sut.quickPayData.value?.replaysOpenPayment)
    }

    @Test
    fun `a rescan of a unified code with an open QuickPay payment replays it without waiting for the node`() = test {
        val bolt11 = "lnbcrt1quickpayopenunified"
        val uri = "bitcoin:bcrt1qtest?lightning=$bolt11"
        enableQuickPay()
        whenever { quickPayRepo.hasOpen(any()) }.thenReturn(true, false)
        stubUnifiedScan(uri = uri, bolt11 = bolt11, amountSats = 500u, payeeNodeId = null)
        whenever(lightningRepo.canSend(500uL)).thenReturn(false)
        sut.setIsAuthenticated(true)

        sut.onScanResult(uri)
        advanceUntilIdle()

        assertEquals(true, sut.quickPayData.value?.replaysOpenPayment)
        assertEquals(Sheet.Send(SendRoute.QuickPay), sut.currentSheet.value)
        verify(lightningRepo, never()).awaitPendingNodeStart()
        verify(lightningRepo, never()).waitForUsableChannels(any())
        verify(lightningRepo, never()).awaitNodeId()
    }

    @Test
    fun `a unified rescan of an open QuickPay payment that crosses a lock never offers savings`() = test {
        val bolt11 = "lnbcrt1quickpayopenlocked"
        val uri = "bitcoin:bcrt1qtest?lightning=$bolt11"
        // A stopped node would keep the invoice without checking it
        whenever(lightningRepo.lightningState).thenReturn(
            MutableStateFlow(
                LightningState(nodeLifecycleState = NodeLifecycleState.Running, lastSuccessfulSyncAt = 1L),
            ),
        )
        sut = createViewModel()
        enableQuickPay()
        stubUnifiedScan(uri = uri, bolt11 = bolt11, amountSats = 5_000u, payeeNodeId = null)
        whenever(lightningRepo.canSend(5_000uL)).thenReturn(false)
        whenever(formatMoneyValue(any())).thenReturn("5000 sats")
        sut.setIsAuthenticated(true)
        runCurrent()
        clearInvocations(toastManager)
        whenever { quickPayRepo.hasOpen(any()) }.doSuspendableAnswer {
            sut.setIsAuthenticated(false)
            sut.setIsAuthenticated(true)
            true
        }

        sut.onScanResult(uri)
        advanceUntilIdle()

        verify(toastManager).enqueue(check { assertEquals("InsufficientSpendingToast", it.testTag) })
        assertNull(sut.quickPayData.value)
        assertNull(sut.currentSheet.value)
    }

    @Test
    fun `a rescan of an open QuickPay payment whose invoice has expired since replays it`() = test {
        val bolt11 = "lnbcrt1quickpayopenexpired"
        val uri = "bitcoin:bcrt1qtest?lightning=$bolt11"
        enableQuickPay()
        stubUnifiedScan(uri = uri, bolt11 = bolt11, amountSats = 5_000u, payeeNodeId = null)
        val expired = lightningInvoice(bolt11, 5_000u, null).copy(isExpired = true)
        whenever { coreService.decode(bolt11) }.thenReturn(Scanner.Lightning(expired))
        whenever { quickPayRepo.hasOpen(any()) }.thenReturn(true)
        sut.setIsAuthenticated(true)

        listOf(uri, bolt11).forEach {
            sut.onScanResult(it)
            advanceUntilIdle()

            assertEquals(true, sut.quickPayData.value?.replaysOpenPayment, it)
            assertEquals(Sheet.Send(SendRoute.QuickPay), sut.currentSheet.value, it)
            sut.hideSheet()
            advanceUntilIdle()
            sut.resetQuickPay()
        }
    }

    @Test
    fun `an expired QuickPay replay whose payment has ended closes instead of offering a swipe`() = test {
        val bolt11 = "lnbcrt1quickpayendedexpired"
        enableQuickPay()
        stubLightningScan(bolt11 = bolt11, amountSats = 500u)
        val expired = lightningInvoice(bolt11, 500u, null).copy(isExpired = true)
        whenever { coreService.decode(bolt11) }.thenReturn(Scanner.Lightning(expired))
        whenever { quickPayRepo.hasOpen(any()) }.thenReturn(true)
        sut.setIsAuthenticated(true)
        sut.onScanResult(bolt11)
        advanceUntilIdle()
        assertEquals(Sheet.Send(SendRoute.QuickPay), sut.currentSheet.value)
        clearInvocations(toastManager)

        assertFalse(sut.fallBackFromQuickPay())
        advanceUntilIdle()

        assertNull(sut.currentSheet.value)
        assertNull(sut.quickPayData.value)
        verify(toastManager).enqueue(check { assertEquals("ExpiredLightningToast", it.testTag) })
    }

    @Test
    fun `a QuickPay invoice that expires after its scan closes instead of offering a swipe`() = test {
        val bolt11 = "lnbcrt1quickpayexpiresafterscan"
        enableQuickPay()
        stubLightningScan(bolt11 = bolt11, amountSats = 500u)
        // Not expired when it was decoded, and past its expiry by the time QuickPay falls back
        val scannedAt = (Clock.System.now() - 1.days).epochSeconds.toULong()
        val invoice = lightningInvoice(bolt11, 500u).copy(timestampSeconds = scannedAt, expirySeconds = 60u)
        whenever { coreService.decode(bolt11) }.thenReturn(Scanner.Lightning(invoice))
        whenever { quickPayRepo.hasOpen(any()) }.thenReturn(true)
        sut.setIsAuthenticated(true)
        sut.onScanResult(bolt11)
        advanceUntilIdle()
        assertEquals(Sheet.Send(SendRoute.QuickPay), sut.currentSheet.value)

        assertFalse(sut.fallBackFromQuickPay())
        advanceUntilIdle()

        assertNull(sut.currentSheet.value)
    }

    @Test
    fun `a unified code of an open QuickPay payment scanned while locked never offers savings`() = test {
        val bolt11 = "lnbcrt1quickpayopendeferred"
        val uri = "bitcoin:bcrt1qtest?lightning=$bolt11"
        whenever(lightningRepo.lightningState).thenReturn(
            MutableStateFlow(
                LightningState(nodeLifecycleState = NodeLifecycleState.Running, lastSuccessfulSyncAt = 1L),
            ),
        )
        sut = createViewModel()
        enableQuickPay()
        stubUnifiedScan(uri = uri, bolt11 = bolt11, amountSats = 5_000u, payeeNodeId = null)
        whenever(lightningRepo.canSend(5_000uL)).thenReturn(false)
        whenever(formatMoneyValue(any())).thenReturn("5000 sats")
        whenever { quickPayRepo.hasOpen(any()) }.thenReturn(true)
        sut.setIsAuthenticated(true)
        runCurrent()
        clearInvocations(toastManager)

        // What a scan deferred while locked carries once the wallet is unlocked
        sut.onScannerSheetResult(uri, suppressQuickPay = true)
        advanceUntilIdle()

        verify(toastManager).enqueue(check { assertEquals("InsufficientSpendingToast", it.testTag) })
        assertNull(sut.currentSheet.value)
    }

    @Test
    fun `a suppressed scan of an open QuickPay payment that spending cannot cover shows the shortfall`() = test {
        val bolt11 = "lnbcrt1quickpayopensuppressed"
        enableQuickPay()
        whenever { quickPayRepo.hasOpen(any()) }.thenReturn(true)
        stubLightningScan(bolt11 = bolt11, amountSats = 500u)
        whenever(lightningRepo.canSend(500uL)).thenReturn(false)
        whenever(formatMoneyValue(any())).thenReturn("500 sats")
        sut.setIsAuthenticated(true)
        runCurrent()
        clearInvocations(toastManager)

        sut.onScannerSheetResult(bolt11, suppressQuickPay = true)
        advanceUntilIdle()

        verify(toastManager).enqueue(check { assertEquals("InsufficientSpendingToast", it.testTag) })
        assertNull(sut.quickPayData.value)
        assertNull(sut.currentSheet.value)
    }

    @Test
    fun `lightning scan uses QuickPay when hash is already open`() = test {
        val bolt11 = "lnbcrt1quickpayopen"
        enableQuickPay(canApply = false)
        whenever { quickPayRepo.hasOpen(any()) }.thenReturn(true)
        stubLightningScan(bolt11 = bolt11, amountSats = 500u)
        sut.setIsAuthenticated(true)

        sut.onScanResult(bolt11)
        advanceUntilIdle()

        assertEquals(QuickPayData.Bolt11(sats = 500u, bolt11 = bolt11), sut.quickPayData.value?.data)
        assertEquals(Sheet.Send(SendRoute.QuickPay), sut.currentSheet.value)
    }

    @Test
    fun `rescan issues a new QuickPay request`() = test {
        val bolt11 = "lnbcrt1quickpayrescan"
        enableQuickPay()
        stubLightningScan(bolt11 = bolt11, amountSats = 500u)

        sut.onScanResult(bolt11)
        advanceUntilIdle()
        val first = assertNotNull(sut.quickPayData.value)
        assertFalse(first.replaysOpenPayment)

        sut.onScanResult(bolt11)
        advanceUntilIdle()
        val second = assertNotNull(sut.quickPayData.value)

        assertEquals(first.data, second.data)
        assertNotEquals(first.id, second.id)
    }

    @Test
    fun `send success replays presentation when duplicates are allowed`() = test {
        val details = NewTransactionSheetDetails(
            type = NewTransactionSheetType.LIGHTNING,
            direction = NewTransactionSheetDirection.SENT,
            paymentHashOrTxId = "replayed-hash",
            sats = 500L,
        )
        sut.sendEffect.test {
            sut.onSendSuccess(details)
            assertEquals(SendEffect.PaymentSuccess, awaitItem())

            sut.onSendSuccess(details)
            expectNoEvents()

            sut.onSendSuccess(details, allowDuplicateHash = true)
            assertEquals(SendEffect.PaymentSuccess, awaitItem())
        }
    }

    @Test
    fun `a payment waits for the screen only after a warning or the PIN`() = test {
        val warnings = persistentListOf(SanityWarning.VALUE_OVER_100_USD)
        val auth = SettingsData(isPinEnabled = true, isPinForPaymentsEnabled = true)
        val reviews = listOf(
            Triple("plain", SettingsData(isPinEnabled = true), persistentListOf<SanityWarning>()),
            Triple("warned", SettingsData(), warnings),
            Triple("pin", auth, persistentListOf()),
        )
        reviews.forEach { (name, settings, confirmed) ->
            val bolt11 = "lnbcrt1$name"
            val invoice = lightningInvoice(bolt11, 1_000u)
            whenever(lightningRepo.payInvoice(bolt11 = bolt11, sats = null))
                .thenReturn(Result.failure(AppError("no route")))
            settingsData.value = settings
            runCurrent()
            setSendState(
                SendUiState(
                    address = bolt11,
                    amount = 1_000u,
                    payMethod = SendMethod.LIGHTNING,
                    decodedInvoice = invoice,
                    confirmedWarnings = confirmed,
                )
            )

            sut.setSendEvent(SendEvent.PayConfirmed)
            runCurrent()
            val atOnce = if (name == "plain") 1 else 0
            verify(lightningRepo, times(atOnce)).payInvoice(eq(bolt11), anyOrNull(), anyOrNull(), any())
            advanceTimeBy(TRANSITION_SCREEN_MS - 1)
            verify(lightningRepo, times(atOnce)).payInvoice(eq(bolt11), anyOrNull(), anyOrNull(), any())

            advanceTimeBy(1)
            runCurrent()
            verify(lightningRepo, times(1)).payInvoice(eq(bolt11), anyOrNull(), anyOrNull(), any())
            advanceUntilIdle()
        }
    }

    @Test
    fun `paying an invoice already paid this session shows its success again`() = test {
        val bolt11 = "lnbcrt1alreadypaid"
        val invoice = lightningInvoice(bolt11, 1_000u)
        val paymentHash = invoice.paymentHash.toHex()
        whenever(lightningRepo.payInvoice(bolt11 = bolt11, sats = null)).thenReturn(Result.success(paymentHash))
        whenever(lightningRepo.settledSparkSendEvent(eq(paymentHash), any())).thenReturn(
            Event.PaymentSuccessful(
                paymentId = "payment_id",
                paymentHash = paymentHash,
                paymentPreimage = "preimage",
                feePaidMsat = 0uL,
            )
        )
        val state = SendUiState(
            address = bolt11,
            amount = 1_000u,
            payMethod = SendMethod.LIGHTNING,
            decodedInvoice = invoice,
        )

        sut.sendEffect.test {
            setSendState(state)
            sut.setSendEvent(SendEvent.PayConfirmed)
            advanceUntilIdle()
            assertEquals(SendEffect.PaymentSuccess, awaitItem())
            stubEarlierSend(paymentHash, bolt11, 1_000u)

            setSendState(state)
            sut.setSendEvent(SendEvent.PayConfirmed)
            advanceUntilIdle()
            assertEquals(SendEffect.PaymentSuccess, awaitItem())
        }
        verify(lightningRepo, times(1)).payInvoice(any(), anyOrNull(), anyOrNull(), any())
    }

    @Test
    fun `repaying an amountless invoice with another amount shows the amount sent`() = test {
        val bolt11 = "lnbcrt1amountless"
        val invoice = lightningInvoice(bolt11, 0u)
        val paymentHash = invoice.paymentHash.toHex()
        whenever(lightningRepo.payInvoice(bolt11 = bolt11, sats = 1_000u)).thenReturn(Result.success(paymentHash))
        whenever(lightningRepo.payInvoice(bolt11 = bolt11, sats = 2_000u)).thenReturn(Result.success(paymentHash))
        whenever(lightningRepo.settledSparkSendEvent(eq(paymentHash), any())).thenReturn(
            Event.PaymentSuccessful(
                paymentId = "payment_id",
                paymentHash = paymentHash,
                paymentPreimage = "preimage",
                feePaidMsat = 0uL,
            )
        )
        val state = SendUiState(address = bolt11, payMethod = SendMethod.LIGHTNING, decodedInvoice = invoice)

        sut.sendEffect.test {
            setSendState(state.copy(amount = 1_000u))
            sut.setSendEvent(SendEvent.PayConfirmed)
            advanceUntilIdle()
            assertEquals(SendEffect.PaymentSuccess, awaitItem())
            stubEarlierSend(paymentHash, bolt11, 1_000u)

            setSendState(state.copy(amount = 2_000u))
            sut.setSendEvent(SendEvent.PayConfirmed)
            advanceUntilIdle()
            assertEquals(SendEffect.PaymentSuccess, awaitItem())
        }
        assertEquals(1_000L, sut.successSendUiState.value.sats)
        verify(lightningRepo, times(1)).payInvoice(any(), anyOrNull(), anyOrNull(), any())
    }

    @Test
    fun `repaying an invoice paid before a restart shows the amount its earlier send paid`() = test {
        val bolt11 = "lnbcrt1beforerestart"
        val invoice = lightningInvoice(bolt11, 0u)
        val paymentHash = invoice.paymentHash.toHex()
        whenever(lightningRepo.payInvoice(bolt11 = bolt11, sats = 2_000u)).thenReturn(Result.success(paymentHash))
        whenever(lightningRepo.settledSparkSendEvent(eq(paymentHash), any())).thenReturn(
            Event.PaymentSuccessful(
                paymentId = "payment_id",
                paymentHash = paymentHash,
                paymentPreimage = "preimage",
                feePaidMsat = 0uL,
            )
        )
        stubEarlierSend(paymentHash, bolt11, 1_000u)
        setSendState(
            SendUiState(address = bolt11, amount = 2_000u, payMethod = SendMethod.LIGHTNING, decodedInvoice = invoice)
        )

        sut.sendEffect.test {
            sut.setSendEvent(SendEvent.PayConfirmed)
            advanceUntilIdle()
            assertEquals(SendEffect.PaymentSuccess, awaitItem())
        }
        assertEquals(1_000L, sut.successSendUiState.value.sats)
        verify(lightningRepo, never()).payInvoice(any(), anyOrNull(), anyOrNull(), any())
    }

    @Test
    fun `a failed earlier send of another invoice with the same hash does not refuse the payment`() = test {
        val bolt11 = "lnbcrt1afterfailed"
        val invoice = lightningInvoice(bolt11, 1_000u)
        val paymentHash = invoice.paymentHash.toHex()
        whenever(lightningRepo.payInvoice(bolt11 = bolt11, sats = null)).thenReturn(Result.success(paymentHash))
        whenever(lightningRepo.settledSparkSendEvent(eq(paymentHash), any())).thenReturn(
            Event.PaymentSuccessful(
                paymentId = "payment_id",
                paymentHash = paymentHash,
                paymentPreimage = "preimage",
                feePaidMsat = 0uL,
            )
        )
        stubEarlierSend(paymentHash, "lnbcrt1otherpayee", 1_000u, PaymentState.FAILED)
        setSendState(
            SendUiState(address = bolt11, amount = 1_000u, payMethod = SendMethod.LIGHTNING, decodedInvoice = invoice)
        )

        sut.sendEffect.test {
            sut.setSendEvent(SendEvent.PayConfirmed)
            advanceUntilIdle()
            assertEquals(SendEffect.PaymentSuccess, awaitItem())
        }
    }

    @Test
    fun `an earlier send recorded without its invoice lets the payment go ahead`() = test {
        val bolt11 = "lnbcrt1migratedsend"
        val invoice = lightningInvoice(bolt11, 1_000u)
        val paymentHash = invoice.paymentHash.toHex()
        whenever(lightningRepo.payInvoice(bolt11 = bolt11, sats = null)).thenReturn(Result.success(paymentHash))
        whenever(lightningRepo.settledSparkSendEvent(eq(paymentHash), any())).thenReturn(
            Event.PaymentSuccessful(
                paymentId = "payment_id",
                paymentHash = paymentHash,
                paymentPreimage = "preimage",
                feePaidMsat = 0uL,
            )
        )
        stubEarlierSend(paymentHash, "migrated:42", 1_000u)
        setSendState(
            SendUiState(address = bolt11, amount = 1_000u, payMethod = SendMethod.LIGHTNING, decodedInvoice = invoice)
        )

        sut.sendEffect.test {
            sut.setSendEvent(SendEvent.PayConfirmed)
            advanceUntilIdle()
            assertEquals(SendEffect.PaymentSuccess, awaitItem())
        }
        verify(lightningRepo, times(1)).payInvoice(any(), anyOrNull(), anyOrNull(), any())
    }

    @Test
    fun `an invoice sharing the payment hash of another paid invoice is refused before sending`() = test {
        val bolt11 = "lnbcrt1samehash"
        val invoice = lightningInvoice(bolt11, 1_000u)
        val paymentHash = invoice.paymentHash.toHex()
        whenever(context.getString(R.string.wallet__send_quickpay__already_paid)).thenReturn("Already paid")
        stubEarlierSend(paymentHash, "lnbcrt1otherpayee", 1_000u)
        setSendState(
            SendUiState(address = bolt11, amount = 1_000u, payMethod = SendMethod.LIGHTNING, decodedInvoice = invoice)
        )

        sut.sendEffect.test {
            sut.setSendEvent(SendEvent.PayConfirmed)
            advanceUntilIdle()
            val error = assertIs<SendEffect.NavigateToError>(awaitItem())
            assertEquals("Already paid", error.failure.message)
        }
        verify(lightningRepo, never()).payInvoice(any(), anyOrNull(), anyOrNull(), any())
    }

    @Test
    fun `a send left while its earlier payment is looked up sends nothing`() = test {
        val bolt11 = "lnbcrt1leftduringlookup"
        val invoice = lightningInvoice(bolt11, 1_000u)
        val paymentHash = invoice.paymentHash.toHex()
        val lookup = CompletableDeferred<Unit>()
        whenever(activityRepo.getActivity(paymentHash)).doSuspendableAnswer {
            lookup.await()
            Result.success(null)
        }
        sut.showSheet(Sheet.Send(SendRoute.Confirm))
        setSendState(
            SendUiState(address = bolt11, amount = 1_000u, payMethod = SendMethod.LIGHTNING, decodedInvoice = invoice)
        )

        sut.sendEffect.test {
            sut.setSendEvent(SendEvent.PayConfirmed)
            advanceUntilIdle()
            sut.hideSheet()
            lookup.complete(Unit)
            advanceUntilIdle()
            expectNoEvents()
        }
        verify(lightningRepo, never()).payInvoice(any(), anyOrNull(), anyOrNull(), any())
    }

    private suspend fun stubEarlierSend(
        paymentHash: String,
        bolt11: String,
        sats: ULong,
        state: PaymentState = PaymentState.SUCCEEDED,
    ) {
        val earlier = mock<LightningActivity> {
            on { value } doReturn sats
            on { txType } doReturn PaymentType.SENT
            on { status } doReturn state
            on { invoice } doReturn bolt11
        }
        whenever(activityRepo.getActivity(paymentHash)).thenReturn(Result.success(BitkitActivity.Lightning(earlier)))
    }

    @Test
    fun `repaying an amountless invoice still pending with another amount shows the pending amount`() = test {
        val bolt11 = "lnbcrt1amountlesspending"
        val invoice = lightningInvoice(bolt11, 0u)
        val paymentHash = invoice.paymentHash.toHex()
        whenever(lightningRepo.payInvoice(bolt11 = bolt11, sats = 2_000u))
            .thenReturn(Result.failure(PaymentPendingException(paymentHash)))
        val earlier = mock<LightningActivity> {
            on { value } doReturn 1_000u
            on { txType } doReturn PaymentType.SENT
            on { status } doReturn PaymentState.PENDING
        }
        whenever(activityRepo.getActivity(paymentHash)).thenReturn(Result.success(BitkitActivity.Lightning(earlier)))
        val state = SendUiState(address = bolt11, payMethod = SendMethod.LIGHTNING, decodedInvoice = invoice)

        sut.sendEffect.test {
            setSendState(state.copy(amount = 2_000u))
            sut.setSendEvent(SendEvent.PayConfirmed)
            advanceUntilIdle()
            val pending = assertIs<SendEffect.NavigateToPending>(expectMostRecentItem())
            assertEquals(1_000L, pending.amount)
        }
    }

    @Test
    fun `repaying an amountless invoice held by spark without activity shows the held amount`() = test {
        val bolt11 = "lnbcrt1amountlessheld"
        val invoice = lightningInvoice(bolt11, 0u)
        val paymentHash = invoice.paymentHash.toHex()
        whenever(lightningRepo.payInvoice(bolt11 = bolt11, sats = 2_000u))
            .thenReturn(Result.failure(PaymentPendingException(paymentHash)))
        whenever(activityRepo.getActivity(paymentHash)).thenReturn(Result.success(null))
        val attempt = SparkSendAttempt(attempt = 0, expiresAt = Long.MAX_VALUE, amountSats = 1_000u)
        val cache = AppCacheData(
            sparkSendAttempts = mapOf(paymentHash to attempt),
            sparkUncertainSends = mapOf(paymentHash to 0L),
        )
        whenever(cacheStore.data).thenReturn(flowOf(cache))
        val state = SendUiState(address = bolt11, payMethod = SendMethod.LIGHTNING, decodedInvoice = invoice)

        sut.sendEffect.test {
            setSendState(state.copy(amount = 2_000u))
            sut.setSendEvent(SendEvent.PayConfirmed)
            advanceUntilIdle()
            val pending = assertIs<SendEffect.NavigateToPending>(expectMostRecentItem())
            assertEquals(1_000L, pending.amount)
        }
    }

    @Test
    fun `repaying an amountless invoice after a failed spark attempt without activity shows the new amount`() = test {
        val bolt11 = "lnbcrt1amountlessdropped"
        val invoice = lightningInvoice(bolt11, 0u)
        val paymentHash = invoice.paymentHash.toHex()
        whenever(lightningRepo.payInvoice(bolt11 = bolt11, sats = 2_000u))
            .thenReturn(Result.failure(PaymentPendingException(paymentHash)))
        whenever(activityRepo.getActivity(paymentHash)).thenReturn(Result.success(null))
        val attempt = SparkSendAttempt(attempt = 1, expiresAt = Long.MAX_VALUE, amountSats = 6_000u)
        whenever(cacheStore.data).thenReturn(flowOf(AppCacheData(sparkSendAttempts = mapOf(paymentHash to attempt))))
        val state = SendUiState(address = bolt11, payMethod = SendMethod.LIGHTNING, decodedInvoice = invoice)

        sut.sendEffect.test {
            setSendState(state.copy(amount = 2_000u))
            sut.setSendEvent(SendEvent.PayConfirmed)
            advanceUntilIdle()
            val pending = assertIs<SendEffect.NavigateToPending>(expectMostRecentItem())
            assertEquals(2_000L, pending.amount)
        }
    }

    @Test
    fun `repaying an amountless invoice held by spark after a failed row shows the held amount`() = test {
        val bolt11 = "lnbcrt1amountlessheldfailed"
        val invoice = lightningInvoice(bolt11, 0u)
        val paymentHash = invoice.paymentHash.toHex()
        whenever(lightningRepo.payInvoice(bolt11 = bolt11, sats = 2_000u))
            .thenReturn(Result.failure(PaymentPendingException(paymentHash)))
        val failed = mock<LightningActivity> {
            on { value } doReturn 5_000u
            on { txType } doReturn PaymentType.SENT
            on { status } doReturn PaymentState.FAILED
        }
        whenever(activityRepo.getActivity(paymentHash)).thenReturn(Result.success(BitkitActivity.Lightning(failed)))
        val attempt = SparkSendAttempt(attempt = 1, expiresAt = Long.MAX_VALUE, amountSats = 6_000u)
        val cache = AppCacheData(
            sparkSendAttempts = mapOf(paymentHash to attempt),
            sparkUncertainSends = mapOf(paymentHash to 0L),
        )
        whenever(cacheStore.data).thenReturn(flowOf(cache))
        val state = SendUiState(address = bolt11, payMethod = SendMethod.LIGHTNING, decodedInvoice = invoice)

        sut.sendEffect.test {
            setSendState(state.copy(amount = 2_000u))
            sut.setSendEvent(SendEvent.PayConfirmed)
            advanceUntilIdle()
            val pending = assertIs<SendEffect.NavigateToPending>(expectMostRecentItem())
            assertEquals(6_000L, pending.amount)
        }
    }

    @Test
    fun `repaying an amountless invoice whose earlier payment failed shows the new amount as pending`() = test {
        val bolt11 = "lnbcrt1amountlessfailed"
        val invoice = lightningInvoice(bolt11, 0u)
        val paymentHash = invoice.paymentHash.toHex()
        whenever(lightningRepo.payInvoice(bolt11 = bolt11, sats = 2_000u))
            .thenReturn(Result.failure(PaymentPendingException(paymentHash)))
        val earlier = mock<LightningActivity> {
            on { value } doReturn 1_000u
            on { txType } doReturn PaymentType.SENT
            on { status } doReturn PaymentState.FAILED
        }
        whenever(activityRepo.getActivity(paymentHash)).thenReturn(Result.success(BitkitActivity.Lightning(earlier)))
        val failedAttempt = SparkSendAttempt(attempt = 0, expiresAt = Long.MAX_VALUE, amountSats = 1_000u)
        val cache = AppCacheData(sparkSendAttempts = mapOf(paymentHash to failedAttempt))
        whenever(cacheStore.data).thenReturn(flowOf(cache))
        val state = SendUiState(address = bolt11, payMethod = SendMethod.LIGHTNING, decodedInvoice = invoice)

        sut.sendEffect.test {
            setSendState(state.copy(amount = 2_000u))
            sut.setSendEvent(SendEvent.PayConfirmed)
            advanceUntilIdle()
            val pending = assertIs<SendEffect.NavigateToPending>(expectMostRecentItem())
            assertEquals(2_000L, pending.amount)
        }
    }

    @Test
    fun `a payment shown by its event during the swipe shows its success once`() = test {
        val bolt11 = "lnbcrt1eventfirst"
        val invoice = lightningInvoice(bolt11, 1_000u)
        val paymentHash = invoice.paymentHash.toHex()
        val details = NewTransactionSheetDetails(
            type = NewTransactionSheetType.LIGHTNING,
            direction = NewTransactionSheetDirection.SENT,
            paymentHashOrTxId = paymentHash,
            sats = 1_000L,
        )
        whenever(lightningRepo.payInvoice(bolt11 = bolt11, sats = null)).doSuspendableAnswer {
            sut.onSendSuccess(details)
            Result.success(paymentHash)
        }
        whenever(lightningRepo.settledSparkSendEvent(eq(paymentHash), any())).thenReturn(
            Event.PaymentSuccessful(
                paymentId = "payment_id",
                paymentHash = paymentHash,
                paymentPreimage = "preimage",
                feePaidMsat = 0uL,
            )
        )
        setSendState(
            SendUiState(address = bolt11, amount = 1_000u, payMethod = SendMethod.LIGHTNING, decodedInvoice = invoice)
        )

        sut.sendEffect.test {
            sut.setSendEvent(SendEvent.PayConfirmed)
            advanceUntilIdle()
            assertEquals(SendEffect.PaymentSuccess, awaitItem())
            expectNoEvents()
        }
    }

    @Test
    fun `QuickPay eligible scan remains deferred and confirms after authenticating`() = test {
        val bolt11 = "lnbcrt1lockedscan"
        enableQuickPay()
        settingsData.value = settingsData.value.copy(
            isPinEnabled = true,
            isPinForPaymentsEnabled = true,
        )
        stubLightningScan(bolt11 = bolt11, amountSats = 500u)

        sut.onScanResult(bolt11)
        advanceUntilIdle()

        assertNull(sut.currentSheet.value)
        assertNull(sut.quickPayData.value)
        verify(coreService, never()).decode(bolt11)

        sut.setIsAuthenticated(true)
        advanceUntilIdle()

        assertNull(sut.quickPayData.value)
        assertEquals(Sheet.Send(SendRoute.Confirm), sut.currentSheet.value)
        verify(coreService).decode(bolt11)
    }

    @Test
    fun `scan still decoding when the wallet locks does not use QuickPay after unlocking`() = test {
        val bolt11 = "lnbcrt1lockedmidscan"
        enableQuickPay()
        stubLightningScan(bolt11 = bolt11, amountSats = 500u)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        whenever { coreService.decode(bolt11) }.doSuspendableAnswer {
            entered.complete(Unit)
            release.await()
            Scanner.Lightning(lightningInvoice(bolt11, 500u))
        }
        sut.setIsAuthenticated(true)
        advanceUntilIdle()

        sut.showScannerSheet()
        sut.onScannerSheetResult(bolt11)
        advanceUntilIdle()
        assertTrue(entered.isCompleted)
        sut.setIsAuthenticated(false)
        advanceUntilIdle()
        sut.setIsAuthenticated(true)
        advanceUntilIdle()

        release.complete(Unit)
        advanceUntilIdle()

        assertNull(sut.quickPayData.value)
        assertEquals(Sheet.Send(SendRoute.Confirm), sut.currentSheet.value)
    }

    @Test
    fun `wallet locking during the QuickPay checks does not use QuickPay`() = test {
        val bolt11 = "lnbcrt1lockedquickpaycheck"
        enableQuickPay()
        stubLightningScan(bolt11 = bolt11, amountSats = 500u)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        whenever { quickPayRepo.canApply(any<ULong>()) }.doSuspendableAnswer {
            entered.complete(Unit)
            release.await()
            Result.success(true)
        }
        sut.setIsAuthenticated(true)
        advanceUntilIdle()

        sut.showScannerSheet()
        sut.onScannerSheetResult(bolt11)
        advanceUntilIdle()
        assertTrue(entered.isCompleted)
        sut.setIsAuthenticated(false)
        advanceUntilIdle()
        sut.setIsAuthenticated(true)
        advanceUntilIdle()

        release.complete(Unit)
        advanceUntilIdle()

        assertNull(sut.quickPayData.value)
    }

    @Test
    fun `payment deeplink is queued until authenticated when PIN is enabled`() = test {
        val bolt11 = "lnbcrt1lockeddeeplink"
        settingsData.value = SettingsData(isPinEnabled = true)
        stubLightningScan(bolt11 = bolt11, amountSats = 500u)

        sut.handleDeeplinkIntent(Intent(Intent.ACTION_VIEW, "lightning:$bolt11".toUri()))
        advanceUntilIdle()

        assertNull(sut.currentSheet.value)

        sut.setIsAuthenticated(true)
        advanceUntilIdle()

        assertEquals(Sheet.Send(SendRoute.Confirm), sut.currentSheet.value)
    }

    @Test
    fun `scan still decoding when the app locks on background does not use QuickPay after the PIN`() = test {
        val bolt11 = "lnbcrt1backgroundlock"
        enableQuickPay()
        settingsData.value = settingsData.value.copy(isPinEnabled = true)
        stubLightningScan(bolt11 = bolt11, amountSats = 500u)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        whenever { coreService.decode(bolt11) }.doSuspendableAnswer {
            entered.complete(Unit)
            release.await()
            Scanner.Lightning(lightningInvoice(bolt11, 500u))
        }
        advanceUntilIdle()
        sut.setIsAuthenticated(true)
        advanceUntilIdle()

        sut.showScannerSheet()
        sut.onScannerSheetResult(bolt11)
        advanceUntilIdle()
        assertTrue(entered.isCompleted)
        // The real lock: the app moves to the background, then the PIN screen unlocks it.
        sut.lockOnBackground()
        assertFalse(sut.isAuthenticated.value)
        sut.setIsAuthenticated(true)
        advanceUntilIdle()

        release.complete(Unit)
        advanceUntilIdle()

        assertNull(sut.quickPayData.value)
        assertEquals(Sheet.Send(SendRoute.Confirm), sut.currentSheet.value)
    }

    @Test
    fun `QuickPay published before the app locks on background does not start after the PIN`() = test {
        val bolt11 = "lnbcrt1lockafterpublish"
        enableQuickPay()
        settingsData.value = settingsData.value.copy(isPinEnabled = true)
        stubLightningScan(bolt11 = bolt11, amountSats = 500u)
        advanceUntilIdle()
        sut.setIsAuthenticated(true)
        advanceUntilIdle()

        sut.showScannerSheet()
        sut.onScannerSheetResult(bolt11)
        advanceUntilIdle()
        val request = assertNotNull(sut.quickPayData.value)
        assertTrue(sut.canStartQuickPay(request))

        // The QuickPay screen is still waiting (navigation, funds) when the app locks; the PIN then unlocks it.
        sut.lockOnBackground()
        assertFalse(sut.canStartQuickPay(request))
        sut.setIsAuthenticated(true)
        advanceUntilIdle()

        assertFalse(sut.canStartQuickPay(request))
    }

    @Test
    fun `QuickPay falling back to review leaves a fixed invoice ready to swipe`() = test {
        val bolt11 = "lnbcrt1fallbacktoreview"
        enableQuickPay()
        stubLightningScan(bolt11 = bolt11, amountSats = 500u)
        val invoice = lightningInvoice(bolt11, 500u).copy(timestampSeconds = Clock.System.now().epochSeconds.toULong())
        whenever { coreService.decode(bolt11) }.thenReturn(Scanner.Lightning(invoice))
        // The spending limit may not be published yet when QuickPay falls back.
        balanceState.value = BalanceState(maxSendOnchainSats = 100_000u)
        advanceUntilIdle()

        sut.showScannerSheet()
        sut.onScannerSheetResult(bolt11)
        advanceUntilIdle()
        assertNotNull(sut.quickPayData.value)

        assertTrue(sut.fallBackFromQuickPay())
        advanceUntilIdle()

        assertNull(sut.quickPayData.value)
        assertEquals(500uL, sut.sendUiState.value.amount)
        assertTrue(sut.sendUiState.value.isAmountInputValid, "Swipe to Pay needs a valid amount")
    }

    @Test
    fun `lockOnBackground requires auth when PIN is enabled`() = test {
        settingsData.value = SettingsData(isPinEnabled = true)
        advanceUntilIdle()
        sut.setIsAuthenticated(true)

        sut.lockOnBackground()
        advanceUntilIdle()

        assertFalse(sut.isAuthenticated.value)
    }

    @Test
    fun `lockOnBackground requires auth without waiting for a suspension`() = test {
        settingsData.value = SettingsData(isPinEnabled = true)
        advanceUntilIdle()
        sut.setIsAuthenticated(true)

        sut.lockOnBackground()

        assertFalse(sut.isAuthenticated.value)
    }

    @Test
    fun `lockOnBackground keeps auth when PIN is disabled`() = test {
        settingsData.value = SettingsData(isPinEnabled = false)
        advanceUntilIdle()
        assertTrue(sut.isAuthenticated.value)

        sut.lockOnBackground()
        advanceUntilIdle()

        assertTrue(sut.isAuthenticated.value)
    }

    @Test
    fun `lockOnBackground keeps auth when no wallet exists`() = test {
        settingsData.value = SettingsData(isPinEnabled = true)
        whenever(walletRepo.walletExists()).thenReturn(false)
        advanceUntilIdle()
        sut.setIsAuthenticated(true)

        sut.lockOnBackground()
        advanceUntilIdle()

        assertTrue(sut.isAuthenticated.value)
    }

    @Test
    fun `resetIsAuthenticatedState keeps the app locked while the wipe gate is up`() = test {
        settingsData.value = SettingsData(isPinEnabled = false)
        wipeState.value = WipeState.Running

        sut.resetIsAuthenticatedState()
        advanceUntilIdle()

        assertFalse(sut.isAuthenticated.value)
    }

    @Test
    fun `a wipe clears the locked wallet receipt and refuses new receipts until it completes`() = test {
        settingsData.value = SettingsData(isPinEnabled = true)
        advanceUntilIdle()
        val details = NewTransactionSheetDetails(
            type = NewTransactionSheetType.LIGHTNING,
            direction = NewTransactionSheetDirection.RECEIVED,
            paymentHashOrTxId = "payment-hash",
            sats = 1L,
        )
        sut.showTransactionSheet(details).join()
        assertEquals(details, sut.transactionSheet.value)
        wipeState.value = WipeState.Running
        runCurrent()
        sut.showTransactionSheet(details).join()
        settingsData.value = SettingsData(isPinEnabled = false)
        wipeState.value = WipeState.Idle
        advanceUntilIdle()
        assertEquals(NewTransactionSheetDetails.EMPTY, sut.transactionSheet.value)
    }

    @Test
    fun `a payment on review closes once its wallet is wiped or its identity is gone`() = test {
        val endings = listOf<() -> Unit>({ adoptedSourceLost.value = true }, { wipeState.value = WipeState.Running })
        for (end in endings) {
            balanceState.value = BalanceState(maxSendOnchainSats = 100_000u)
            openRequest(incomingRequest(), onchainDestination(2_000u))
            assertIs<Sheet.Send>(sut.currentSheet.value)

            end()
            advanceUntilIdle()

            assertNull(sut.currentSheet.value)
        }
    }

    @Test
    fun `a scan that waits is dropped once the identity is gone, and holds nothing up`() = test {
        val bolt11 = "lnbcrt1sourcelost"
        enablePaykitUi()
        stubLightningScan(bolt11 = bolt11, amountSats = 500u)
        pubkyPublicKey.value = testPublicKey
        whenever(pubkyRepo.hasSecretKey()).thenReturn(true)
        val authUrl = "pubkyauth://signin_grant"
        sut.handleDeeplinkIntent(Intent(Intent.ACTION_VIEW, authUrl.toUri()))
        advanceUntilIdle()
        sut.handleDeeplinkIntent(Intent(Intent.ACTION_VIEW, "lightning:$bolt11".toUri()))
        advanceUntilIdle()
        assertEquals(Sheet.PubkyAuth(authUrl), sut.currentSheet.value)

        adoptedSourceLost.value = true
        advanceUntilIdle()
        assertNull(sut.currentSheet.value)

        // Nor does it open later, such as after an unlock.
        sut.setIsAuthenticated(false)
        sut.setIsAuthenticated(true)
        advanceUntilIdle()
        assertNull(sut.currentSheet.value)
        assertTrue(presentTimedSheet(TimedSheetType.BACKUP))
    }

    @Test
    fun `backgrounding a blocked app does not reread an unavailable keychain`() = test {
        settingsData.value = SettingsData(isPinEnabled = true)
        advanceUntilIdle()
        wipeState.value = WipeState.Blocked(RuntimeException("keychain unreadable"))
        whenever(walletRepo.walletExists()).thenThrow(IllegalStateException("keychain unreadable"))

        sut.lockOnBackground()

        assertFalse(sut.isAuthenticated.value)
    }

    @Test
    fun `raising the wipe gate locks an unlocked session`() = test {
        settingsData.value = SettingsData(isPinEnabled = true)
        advanceUntilIdle()
        sut.setIsAuthenticated(true)

        wipeState.value = WipeState.Running
        advanceUntilIdle()

        assertFalse(sut.isAuthenticated.value)
    }

    @Test
    fun `setIsAuthenticated cannot unlock while the wipe state is unknown`() = test {
        settingsData.value = SettingsData(isPinEnabled = true)
        advanceUntilIdle()
        wipeState.value = WipeState.Blocked(RuntimeException("keychain unreadable"))

        sut.setIsAuthenticated(true)

        assertFalse(sut.isAuthenticated.value)
    }

    @Test
    fun `lowering the wipe gate without a wipe unlocks a wallet without a PIN`() = test {
        settingsData.value = SettingsData(isPinEnabled = false)
        wipeState.value = WipeState.Blocked(RuntimeException("keychain unreadable"))
        advanceUntilIdle()
        assertFalse(sut.isAuthenticated.value)

        wipeState.value = WipeState.Idle
        advanceUntilIdle()

        assertTrue(sut.isAuthenticated.value)
    }

    @Test
    fun `lowering the wipe gate without a wipe keeps a PIN-protected wallet locked`() = test {
        settingsData.value = SettingsData(isPinEnabled = true)
        wipeState.value = WipeState.Blocked(RuntimeException("keychain unreadable"))
        advanceUntilIdle()

        wipeState.value = WipeState.Idle
        advanceUntilIdle()

        assertFalse(sut.isAuthenticated.value)
    }

    @Test
    fun `validatePin succeeds only when the verifier accepts the PIN`() = test {
        whenever(pinVerifier.verify("1234")).thenReturn(PinResult.Correct)
        whenever(pinVerifier.verify("0000")).thenReturn(PinResult.LockedOut)
        whenever(pinVerifier.verify("1111")).thenReturn(PinResult.Incorrect(attemptsRemaining = 3))
        whenever(pinVerifier.verify("2222")).thenReturn(PinResult.Unavailable)
        clearInvocations(toastManager)

        assertTrue(sut.validatePin("1234"))
        assertFalse(sut.validatePin("0000"))
        assertFalse(sut.validatePin("1111"))
        assertFalse(sut.validatePin("2222"))
        verify(toastManager).enqueue(check { assertEquals(Toast.ToastType.ERROR, it.type) })
    }

    @Test
    fun `a PIN check that ends after the app was locked does not unlock it`() = test {
        settingsData.value = SettingsData(isPinEnabled = true)
        advanceUntilIdle()
        val releaseCheck = CompletableDeferred<Unit>()
        whenever(pinVerifier.verify("1234")).doSuspendableAnswer {
            releaseCheck.await()
            PinResult.Correct
        }
        val check = async { sut.validatePin("1234") }
        runCurrent()

        sut.lockOnBackground()
        releaseCheck.complete(Unit)

        assertFalse(check.await())
        verify(pinVerifier).verify("1234")
        whenever(pinVerifier.verify("1234")).thenReturn(PinResult.Correct)
        assertTrue(sut.validatePin("1234"))
    }

    @Test
    fun `lockOnBackground keeps auth in recovery mode`() = test {
        settingsData.value = SettingsData(isPinEnabled = true)
        isRecoveryMode.value = true
        advanceUntilIdle()
        sut.setIsAuthenticated(true)

        sut.lockOnBackground()
        advanceUntilIdle()

        assertTrue(sut.isAuthenticated.value)
    }

    @Test
    fun `payment deeplink received after background lock flushes after unlock`() = test {
        val bolt11 = "lnbcrt1backgroundlockdeeplink"
        settingsData.value = SettingsData(isPinEnabled = true)
        stubLightningScan(bolt11 = bolt11, amountSats = 500u)
        advanceUntilIdle()
        sut.setIsAuthenticated(true)
        sut.lockOnBackground()
        advanceUntilIdle()

        sut.handleDeeplinkIntent(Intent(Intent.ACTION_VIEW, "lightning:$bolt11".toUri()))
        advanceUntilIdle()

        assertNull(sut.currentSheet.value)
        verify(coreService, never()).decode(bolt11)

        sut.setIsAuthenticated(true)
        advanceUntilIdle()

        assertEquals(Sheet.Send(SendRoute.Confirm), sut.currentSheet.value)
        verify(coreService).decode(bolt11)
    }

    @Test
    fun `amount warning confirmation is ignored after background lock`() = test {
        settingsData.value = SettingsData(isPinEnabled = true)
        advanceUntilIdle()
        sut.setIsAuthenticated(true)
        setUnifiedState(amount = 1000u)
        sut.lockOnBackground()
        advanceUntilIdle()

        sut.setSendEvent(SendEvent.ConfirmAmountWarning(SanityWarning.VALUE_OVER_100_USD))
        advanceUntilIdle()

        assertTrue(sut.sendUiState.value.confirmedWarnings.isEmpty())
        assertFalse(sut.sendUiState.value.shouldConfirmPay)

        sut.setIsAuthenticated(true)
        sut.setSendEvent(SendEvent.ConfirmAmountWarning(SanityWarning.VALUE_OVER_100_USD))
        advanceUntilIdle()

        assertEquals(listOf(SanityWarning.VALUE_OVER_100_USD), sut.sendUiState.value.confirmedWarnings)
    }

    @Test
    fun `payment deeplink received with a sheet open closes it on unlock`() = test {
        val bolt11 = "lnbcrt1backgroundlocksheet"
        settingsData.value = SettingsData(isPinEnabled = true)
        stubLightningScan(bolt11 = bolt11, amountSats = 500u)
        advanceUntilIdle()
        sut.setIsAuthenticated(true)
        sut.showSheet(Sheet.Receive())
        advanceUntilIdle()
        assertTrue(sut.currentSheet.value is Sheet.Receive)

        sut.lockOnBackground()
        sut.handleDeeplinkIntent(Intent(Intent.ACTION_VIEW, "lightning:$bolt11".toUri()))
        advanceUntilIdle()

        assertTrue(sut.currentSheet.value is Sheet.Receive)
        verify(coreService, never()).decode(bolt11)

        sut.setIsAuthenticated(true)
        advanceUntilIdle()

        assertEquals(Sheet.Send(SendRoute.Confirm), sut.currentSheet.value)
        verify(coreService).decode(bolt11)
    }

    @Test
    fun `payment deeplink received with a high priority sheet open keeps it on unlock`() = test {
        val bolt11 = "lnbcrt1backgroundlockpriority"
        settingsData.value = SettingsData(isPinEnabled = true)
        stubLightningScan(bolt11 = bolt11, amountSats = 500u)
        advanceUntilIdle()
        sut.setIsAuthenticated(true)
        sut.showSheet(Sheet.Pin())
        advanceUntilIdle()

        sut.lockOnBackground()
        sut.handleDeeplinkIntent(Intent(Intent.ACTION_VIEW, "lightning:$bolt11".toUri()))
        advanceUntilIdle()

        sut.setIsAuthenticated(true)
        advanceUntilIdle()

        assertEquals(Sheet.Pin(), sut.currentSheet.value)
        verify(coreService, never()).decode(bolt11)

        sut.hideSheet()
        advanceUntilIdle()

        assertEquals(Sheet.Send(SendRoute.Confirm), sut.currentSheet.value)
        verify(coreService).decode(bolt11)
    }

    @Test
    fun `payment deeplink deferred by the lock skips QuickPay on unlock`() = test {
        val bolt11 = "lnbcrt1backgroundlockquickpay"
        enableQuickPay()
        settingsData.value = settingsData.value.copy(isPinEnabled = true)
        stubLightningScan(bolt11 = bolt11, amountSats = 500u)
        advanceUntilIdle()
        sut.setIsAuthenticated(true)
        sut.lockOnBackground()
        advanceUntilIdle()

        sut.handleDeeplinkIntent(Intent(Intent.ACTION_VIEW, "lightning:$bolt11".toUri()))
        advanceUntilIdle()

        sut.setIsAuthenticated(true)
        advanceUntilIdle()

        assertNull(sut.quickPayData.value)
        assertEquals(Sheet.Send(SendRoute.Confirm), sut.currentSheet.value)
    }

    @Test
    fun `duplicate locked scans are queued once`() = test {
        val bolt11 = "lnbcrt1lockeddup"
        settingsData.value = SettingsData(isPinEnabled = true)
        stubLightningScan(bolt11 = bolt11, amountSats = 500u)

        sut.onScanResult(bolt11)
        sut.onScanResult(bolt11)
        advanceUntilIdle()

        sut.setIsAuthenticated(true)
        advanceUntilIdle()

        assertEquals(Sheet.Send(SendRoute.Confirm), sut.currentSheet.value)

        sut.hideSheet()
        advanceUntilIdle()

        assertNull(sut.currentSheet.value)
    }

    @Test
    fun `new scan waits for an active locked replay`() = test {
        val lockedInvoice = "lnbcrt1activelockedreplay"
        val newInvoice = "lnbcrt1afteractivelockedreplay"
        val markerReadStarted = CompletableDeferred<Unit>()
        val releaseMarkerRead = CompletableDeferred<Unit>()
        whenever(backupRepo.hasPendingWalletRestore()).doSuspendableAnswer {
            markerReadStarted.complete(Unit)
            releaseMarkerRead.await()
            false
        }
        val lockedScanStarted = CompletableDeferred<Unit>()
        val finishLockedScan = CompletableDeferred<Unit>()
        var newScanDecodeCount = 0
        settingsData.value = SettingsData(isPinEnabled = true)
        whenever(coreService.decode(lockedInvoice)).doSuspendableAnswer {
            lockedScanStarted.complete(Unit)
            finishLockedScan.await()
            Scanner.Lightning(lightningInvoice(lockedInvoice, 500u))
        }
        whenever(coreService.decode(newInvoice)).doSuspendableAnswer {
            newScanDecodeCount += 1
            Scanner.Lightning(lightningInvoice(newInvoice, 600u))
        }
        whenever(lightningRepo.canSend(any())).thenReturn(true)

        sut.onScanResult(lockedInvoice)
        runCurrent()
        assertTrue(markerReadStarted.isCompleted)
        sut.setIsAuthenticated(true)
        assertFalse(lockedScanStarted.isCompleted)
        releaseMarkerRead.complete(Unit)
        lockedScanStarted.await()
        sut.onScanResult(newInvoice)
        runCurrent()

        assertEquals(0, newScanDecodeCount)

        finishLockedScan.complete(Unit)
        sut.currentSheet.first { it is Sheet.Send }

        assertEquals(500u, sut.sendUiState.value.amount)

        sut.hideSheet()
        sut.currentSheet.first { it is Sheet.Send && sut.sendUiState.value.amount == 600uL }

        assertEquals(1, newScanDecodeCount)
    }

    @Test
    fun `deferred scan waits for an active sheet transition`() = test {
        val firstInvoice = "lnbcrt1sheettransitionfirst"
        val secondInvoice = "lnbcrt1sheettransitionsecond"
        val firstScanStarted = CompletableDeferred<Unit>()
        val finishFirstScan = CompletableDeferred<Unit>()
        var secondScanDecodeCount = 0
        settingsData.value = SettingsData(isPinEnabled = true)
        whenever(coreService.decode(firstInvoice)).doSuspendableAnswer {
            firstScanStarted.complete(Unit)
            finishFirstScan.await()
            Scanner.Lightning(lightningInvoice(firstInvoice, 500u))
        }
        whenever(coreService.decode(secondInvoice)).doSuspendableAnswer {
            secondScanDecodeCount += 1
            Scanner.Lightning(lightningInvoice(secondInvoice, 600u))
        }
        whenever(lightningRepo.canSend(any())).thenReturn(true)

        sut.onScanResult(firstInvoice)
        sut.setIsAuthenticated(true)
        firstScanStarted.await()
        sut.showSheet(Sheet.ConnectionClosed)
        sut.onScanResult(secondInvoice)

        finishFirstScan.complete(Unit)
        runCurrent()

        assertNull(sut.currentSheet.value)
        assertEquals(0, secondScanDecodeCount)
        assertEquals(500u, sut.sendUiState.value.amount)

        advanceTimeBy(TRANSITION_SCREEN_MS)
        runCurrent()

        assertEquals(Sheet.Send(SendRoute.Confirm), sut.currentSheet.value)
        assertEquals(0, secondScanDecodeCount)
        assertEquals(500u, sut.sendUiState.value.amount)

        sut.hideSheet()
        sut.currentSheet.first { it is Sheet.Send && sut.sendUiState.value.amount == 600uL }

        assertEquals(1, secondScanDecodeCount)
    }

    @Test
    fun `active locked replay ignores the same scan`() = test {
        val bolt11 = "lnbcrt1duplicatelockedreplay"
        val scanStarted = CompletableDeferred<Unit>()
        val finishScan = CompletableDeferred<Unit>()
        var decodeCount = 0
        settingsData.value = SettingsData(isPinEnabled = true)
        whenever(coreService.decode(bolt11)).doSuspendableAnswer {
            decodeCount += 1
            scanStarted.complete(Unit)
            finishScan.await()
            Scanner.Lightning(lightningInvoice(bolt11, 500u))
        }
        whenever(lightningRepo.canSend(any())).thenReturn(true)

        sut.onScanResult(bolt11)
        sut.setIsAuthenticated(true)
        scanStarted.await()
        sut.onScanResult(bolt11)
        finishScan.complete(Unit)
        sut.currentSheet.first { it is Sheet.Send }

        assertEquals(1, decodeCount)

        sut.hideSheet()
        advanceUntilIdle()

        assertNull(sut.currentSheet.value)
        assertEquals(1, decodeCount)
    }

    @Test
    fun `timed intro waits for unlock and an idle sheet host before recording seen`() = test {
        sut.setIsAuthenticated(false)
        assertFalse(presentTimedSheet(TimedSheetType.USDT))
        assertFalse(settingsData.value.hasSeenUsdtIntro)
        sut.setIsAuthenticated(true)
        advanceUntilIdle()
        verify(timedSheetManager, atLeastOnce()).reevaluate()
        sut.showSheet(Sheet.Receive())
        advanceUntilIdle()
        assertFalse(presentTimedSheet(TimedSheetType.USDT))
        sut.showSheet(Sheet.Send(SendRoute.Confirm))
        runCurrent()
        assertFalse(presentTimedSheet(TimedSheetType.USDT))
        advanceUntilIdle()
        assertEquals(Sheet.Send(SendRoute.Confirm), sut.currentSheet.value)
        sut.hideSheet()
        advanceUntilIdle()
        verify(timedSheetManager, atLeastOnce()).reevaluate()
        assertTrue(presentTimedSheet(TimedSheetType.USDT))
        assertEquals(Sheet.TimedSheet(TimedSheetType.USDT), sut.currentSheet.value)
        assertFalse(settingsData.value.hasSeenUsdtIntro)
        sut.onSheetVisible(Sheet.TimedSheet(TimedSheetType.USDT))
        assertFalse(settingsData.value.hasSeenUsdtIntro)
        sut.setIsAuthenticated(false)
        sut.onSheetVisible(sut.currentSheet.value)
        advanceUntilIdle()
        assertFalse(settingsData.value.hasSeenUsdtIntro)
        sut.setIsAuthenticated(true)
        sut.onSheetVisible(sut.currentSheet.value)
        advanceUntilIdle()
        assertTrue(settingsData.value.hasSeenUsdtIntro)
    }

    @Test
    fun `a payment request sheet visible under the lock is marked shown only once unlocked`() = test {
        val request = paymentRequest(1)
        sut.setIsAuthenticated(true)
        sut.showSheet(Sheet.Send(SendRoute.Confirm, request = request))
        advanceUntilIdle()
        val sheet = sut.currentSheet.value
        assertIs<Sheet.Send>(sheet)

        sut.setIsAuthenticated(false)
        sut.onSheetVisible(sheet)
        advanceUntilIdle()
        verifyBlocking(paymentRequestPresenter, never()) { markShown(any()) }

        sut.setIsAuthenticated(true)
        sut.onSheetVisible(sheet)
        advanceUntilIdle()
        verifyBlocking(paymentRequestPresenter) { markShown(request) }
    }

    @Test
    fun `the user hears of a request that expired unopened, and not of the opened one`() = test {
        val opened = paymentRequest(1)
        sut.showSheet(Sheet.Send(SendRoute.Confirm, request = opened))
        advanceUntilIdle()
        clearInvocations(toastManager)

        expiredRequests.emit(listOf(opened))
        advanceUntilIdle()
        verify(toastManager, never()).enqueue(any())

        expiredRequests.emit(listOf(opened, paymentRequest(2)))
        advanceUntilIdle()
        verify(toastManager).enqueue(check { assertEquals("PaymentRequestExpiredToast", it.testTag) })
    }

    private fun paymentRequest(seed: Byte) = PaykitIncomingRequest(
        id = RequestId(ByteArray(32), ByteArray(32) { seed }),
        payee = "pubky",
        amount = Amount("btc", "0.0001"),
        note = "",
        createdAtMs = 0L,
        expiresAtMs = null,
        status = PaykitIncomingRequest.Status.PAYABLE,
        manualOnly = false,
    )

    @Test
    fun `an allowance sheet is marked shown once it is visible`() = test {
        sut.setIsAuthenticated(true)
        sut.showSheet(Sheet.Allowance(AllowanceRoute.Review("record")))
        advanceUntilIdle()

        sut.onSheetVisible(sut.currentSheet.value)
        advanceUntilIdle()

        verifyBlocking(paymentRequestPresenter) { markAllowanceShown("record") }
    }

    @Test
    fun `an automatic payment tells the user whom it paid and how much`() = test {
        turnNotificationsOff()
        whenever(context.getString(R.string.subscriptions__allowance_executed_title)).thenReturn("Payment Sent")
        whenever(context.getString(R.string.subscriptions__allowance_executed_description))
            .thenReturn("{amount} to {name}")
        whenever(currencyRepo.convertSatsToFiat(any(), anyOrNull()))
            .thenReturn(Result.failure(IllegalStateException("No rate")))
        runCurrent()

        allowanceEvents.emit(PaykitAllowanceEvent.PaidAutomatically("a1", testPublicKey, 4_000uL))
        runCurrent()

        val name = PubkyPublicKeyFormat.display(testPublicKey)
        inOrder(toastManager, automaticPayments) {
            verify(toastManager).enqueue(
                argThat { testTag == "AllowancePaidToast" && description == "4000 sats to $name" }
            )
            verifyBlocking(automaticPayments) { onPaidTold("a1") }
        }
    }

    @Test
    fun `notices of automatic payments that still wait to be shown go with their identity`() = test {
        turnNotificationsOff()
        whenever(context.getString(R.string.subscriptions__allowance_executed_title)).thenReturn("Payment Sent")
        whenever(context.getString(R.string.subscriptions__allowance_executed_description))
            .thenReturn("{amount} to {name}")
        whenever(context.getString(R.string.subscriptions__allowance_limit_title)).thenReturn("")
        whenever(context.getString(R.string.subscriptions__allowance_limit_description)).thenReturn("")
        whenever(context.getString(R.string.subscriptions__allowance_offer_accepted_title)).thenReturn("")
        whenever(context.getString(R.string.subscriptions__allowance_offer_accepted_description)).thenReturn("{name}")
        whenever(context.getString(R.string.subscriptions__allowance_offers_accepted_description)).thenReturn("")
        whenever(currencyRepo.convertSatsToFiat(any(), anyOrNull()))
            .thenReturn(Result.failure(IllegalStateException("No rate")))
        sut.setIsAuthenticated(false)
        val toasts = ToastQueueManager(backgroundScope)
        whenever(toastManager.enqueue(any())).thenAnswer { toasts.enqueue(it.getArgument(0)) }
        whenever(toastManager.dismissTagged(any())).thenAnswer { toasts.dismissTagged(it.getArgument(0)) }
        val shown = Toast(type = Toast.ToastType.INFO, title = "Shown", autoHide = false, interruptible = false)
        toasts.enqueue(shown)
        runCurrent()
        allowanceEvents.emit(PaykitAllowanceEvent.PaidAutomatically("a1", testPublicKey, 4_000uL))
        allowanceEvents.emit(PaykitAllowanceEvent.LimitReached(testPublicKey, 4_000uL))
        allowanceOffers.value = listOf(acceptedOffer())
        runCurrent()
        verify(toastManager).enqueue(argThat { testTag == "AllowancePaidToast" })
        verify(toastManager).enqueue(argThat { testTag == "AllowanceLimitToast" })
        verify(toastManager).enqueue(argThat { testTag == "AllowanceOfferAcceptedToast" })

        signInEnds.emit(Unit)
        runCurrent()
        assertEquals(shown, toasts.currentToast.value)
        toasts.dismissCurrentToast()

        assertNull(toasts.currentToast.value)
    }

    @Test
    fun `notifications about allowances go with their identity, and no other does`() = test {
        val app = ApplicationProvider.getApplicationContext<Application>()
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val posted = shadowOf(app.getSystemService(NotificationManager::class.java))
        whenever(currencyRepo.convertSatsToFiat(any(), anyOrNull()))
            .thenReturn(Result.failure(IllegalStateException("No rate")))
        sut.viewModelScope.cancel()
        sut = createViewModel(context = app)
        sut.setIsAuthenticated(false)
        app.pushNotification(title = "Payment Received", text = "")
        val other = posted.allNotifications.single()
        runCurrent()

        allowanceEvents.emit(PaykitAllowanceEvent.PaidAutomatically("a1", testPublicKey, 4_000uL))
        allowanceEvents.emit(PaykitAllowanceEvent.LimitReached(testPublicKey, 4_000uL))
        allowanceOffers.value = listOf(acceptedOffer())
        runCurrent()
        assertEquals(4, posted.size())

        // As once the wallet closes, also in a later run of the app.
        PaykitRequestNotifications(app, isEnabled = true).clear()
        assertEquals(listOf(other), posted.allNotifications)

        // The next identity has its own.
        allowanceEvents.emit(PaykitAllowanceEvent.PaidAutomatically("a2", testPublicKey, 5_000uL))
        runCurrent()
        assertEquals(2, posted.size())
        verify(toastManager, never()).enqueue(any())
    }

    @Test
    fun `a contact last seen is named before the contacts are loaded`() = test {
        turnNotificationsOff()
        whenever(context.getString(R.string.subscriptions__allowance_executed_title)).thenReturn("Payment Sent")
        whenever(context.getString(R.string.subscriptions__allowance_executed_description))
            .thenReturn("{amount} to {name}")
        whenever(currencyRepo.convertSatsToFiat(any(), anyOrNull()))
            .thenReturn(Result.failure(IllegalStateException("No rate")))
        val contact = PubkyProfile.placeholder(testPublicKey).copy(name = "Carol")
        namedContacts.value = listOf(contact)
        runCurrent()

        assertEquals(contact, sut.contactProfile(testPublicKey))
        allowanceEvents.emit(PaykitAllowanceEvent.PaidAutomatically("a1", testPublicKey, 4_000uL))
        runCurrent()

        verify(toastManager).enqueue(argThat { description == "4000 sats to Carol" })
    }

    @Test
    fun `limit reached behind the pin screen still notifies`() = test {
        turnNotificationsOff()
        whenever(context.getString(R.string.subscriptions__allowance_limit_title)).thenReturn("")
        whenever(context.getString(R.string.subscriptions__allowance_limit_description)).thenReturn("")
        App.currentActivity = CurrentActivity().also { it.onActivityStarted(mock<Activity>()) }
        sut.setIsAuthenticated(false)
        runCurrent()
        clearInvocations(toastManager)

        allowanceEvents.emit(PaykitAllowanceEvent.LimitReached(testPublicKey, 4_000uL))
        runCurrent()

        verify(toastManager).enqueue(argThat { testTag == "AllowanceLimitToast" })
    }

    @Test
    fun `limit reached in the unlocked foreground posts nothing`() = test {
        turnNotificationsOff()
        App.currentActivity = CurrentActivity().also { it.onActivityStarted(mock<Activity>()) }
        sut.setIsAuthenticated(true)
        runCurrent()
        clearInvocations(toastManager)

        allowanceEvents.emit(PaykitAllowanceEvent.LimitReached(testPublicKey, 4_000uL))
        runCurrent()

        verify(toastManager, never()).enqueue(argThat { testTag == "AllowanceLimitToast" })
    }

    private fun turnNotificationsOff() {
        val notificationManager = mock<NotificationManager> { on { areNotificationsEnabled() } doReturn false }
        whenever(context.getSystemService(Context.NOTIFICATION_SERVICE)).thenReturn(notificationManager)
    }

    private fun acceptedOffer() = PaykitAllowance(
        id = "record",
        counterparty = testPublicKey,
        role = PaykitAllowance.Role.ALLOWEE,
        lifecycle = AllowanceStatus.ACCEPTED,
        isProposedByMe = false,
        perPaymentMaxSats = 1_000uL,
        monthlyLimitSats = 10_000uL,
    )

    @Test
    fun `an offer accepted without asking is announced, then marked`() = test {
        turnNotificationsOff()
        whenever(context.getString(R.string.subscriptions__allowance_offer_accepted_description))
            .thenReturn("{name} set up an allowance for you")
        whenever(context.getString(R.string.subscriptions__allowance_offers_accepted_description)).thenReturn("")
        whenever(context.getString(R.string.subscriptions__allowance_offer_accepted_title))
            .thenReturn("Allowance Added")
        val offer = acceptedOffer()

        allowanceOffers.value = listOf(offer)
        advanceUntilIdle()

        val name = PubkyPublicKeyFormat.display(testPublicKey)
        verify(toastManager).enqueue(
            argThat {
                testTag == "AllowanceOfferAcceptedToast" && description == "$name set up an allowance for you"
            }
        )
        verify(walletAllowances).markOffersAnnounced(listOf(offer))
    }

    @Test
    fun `a subscription review is marked shown once it is visible, its details never`() = test {
        sut.setIsAuthenticated(true)
        sut.showSheet(Sheet.Subscription(SubscriptionRoute.Details("subscription")))
        advanceUntilIdle()
        sut.onSheetVisible(sut.currentSheet.value)
        advanceUntilIdle()
        verifyBlocking(paymentRequestPresenter, never()) { markSubscriptionShown(any()) }

        sut.showSheet(Sheet.Subscription(SubscriptionRoute.Review("subscription")))
        advanceUntilIdle()
        sut.onSheetVisible(sut.currentSheet.value)
        advanceUntilIdle()

        verifyBlocking(paymentRequestPresenter) { markSubscriptionShown("subscription") }
    }

    @Test
    fun `a tapped request notification or subscription reminder asks for its payment`() = test {
        sut.onPaykitNotificationTapped("payment")

        verify(paymentRequestPresenter).open("payment")
    }

    @Test
    fun `a tapped notification leaves the review it names open, and asks for any other`() = test {
        sut.setIsAuthenticated(true)
        val request = paymentRequest(1)
        val reviews = listOf(
            Sheet.Send(SendRoute.Confirm, request = request) to request.key,
            Sheet.Subscription(SubscriptionRoute.Review("1")) to "subscription:1",
            Sheet.Allowance(AllowanceRoute.Review("1")) to "allowance:1",
        )
        for ((sheet, key) in reviews) {
            clearInvocations(paymentRequestPresenter)
            sut.showSheet(sheet)
            advanceUntilIdle()

            sut.onPaykitNotificationTapped(key)
            verify(paymentRequestPresenter, never()).open(any())

            for (other in listOf("subscription:2", "allowance:2") + reviews.map { it.second } - key) {
                sut.onPaykitNotificationTapped(other)
                verify(paymentRequestPresenter).open(other)
            }
        }
        sut.showSheet(Sheet.Subscription(SubscriptionRoute.Details("1")))
        advanceUntilIdle()
        clearInvocations(paymentRequestPresenter)
        sut.onPaykitNotificationTapped("subscription:1")
        verify(paymentRequestPresenter).open("subscription:1")
    }

    @Test
    fun `a tapped offer that waits no more says so`() = test {
        whenever(context.getString(R.string.subscriptions__unavailable)).thenReturn("no subscription")
        whenever(context.getString(R.string.subscriptions__allowance_error_unavailable)).thenReturn("no allowance")
        val texts = mapOf(
            PaykitOffer.Kind.SUBSCRIPTION to "no subscription",
            PaykitOffer.Kind.ALLOWANCE to "no allowance",
        )
        for ((kind, text) in texts) {
            clearInvocations(toastManager)

            sut.toastGoneOffer(kind)
            advanceUntilIdle()

            verify(toastManager).enqueue(check { assertEquals(text, it.description) })
        }
    }

    @Test
    fun `a tapped request that can't be paid any more says why`() = test {
        val request = paymentRequest(1)
        val past = request.copy(expiresAtMs = 1L)
        val ends = listOf(
            null to "PaymentRequestUnavailableToast",
            request.copy(status = PaykitIncomingRequest.Status.CANCELLED) to "PaymentRequestUnavailableToast",
            past.copy(status = PaykitIncomingRequest.Status.EXPIRED) to "PaymentRequestExpiredToast",
            request.copy(status = PaykitIncomingRequest.Status.PAID) to "AllowanceRequestPaidToast",
            request.copy(status = PaykitIncomingRequest.Status.MAY_BE_PAID) to "PaymentRequestPendingToast",
            request.copy(status = PaykitIncomingRequest.Status.BEING_PAID) to "PaymentRequestPendingToast",
            request.copy(status = PaykitIncomingRequest.Status.BEING_PAID, awaitsAutomaticPayment = true) to
                "AllowancePaymentInProgressToast",
            // Bitkit warns of a payment that may have gone out, though Paykit lists the request as open.
            request to "PaymentRequestPendingToast",
        )
        for ((end, testTag) in ends) {
            clearInvocations(toastManager)

            sut.toastGoneRequest(end)
            advanceUntilIdle()

            verify(toastManager).enqueue(check { assertEquals(testTag, it.testTag) })
        }
    }

    @Test
    fun `idle sheet host only retries an unseen undecided USDT intro`() = test {
        sut.setIsAuthenticated(true)
        advanceUntilIdle()
        for ((seen, preference) in listOf(
            true to UsdtPreference.UNDECIDED,
            false to UsdtPreference.ENABLED,
            false to UsdtPreference.DISABLED,
        )) {
            settingsData.value = settingsData.value.copy(hasSeenUsdtIntro = seen, usdtPreference = preference)
            sut.showSheet(Sheet.Receive())
            advanceUntilIdle()
            clearInvocations(timedSheetManager)
            sut.hideSheet()
            advanceUntilIdle()
            verify(timedSheetManager, never()).reevaluate()
        }
        sut.checkTimedSheets()
        verify(timedSheetManager).onHomeScreenEntered(any(), any())
    }

    @Test
    fun `dismissing the USDT intro before it is visible does not rerun the timed queue`() = test {
        sut.setIsAuthenticated(true)
        advanceUntilIdle()
        assertTrue(presentTimedSheet(TimedSheetType.USDT))
        timedSheetType.value = TimedSheetType.USDT
        advanceUntilIdle()
        clearInvocations(timedSheetManager)

        sut.hideSheet()
        timedSheetType.value = null
        advanceUntilIdle()
        assertFalse(settingsData.value.hasSeenUsdtIntro)
        sut.showSheet(Sheet.Receive())
        advanceUntilIdle()
        sut.hideSheet()
        advanceUntilIdle()

        verify(timedSheetManager, never()).reevaluate()
    }

    @Test
    fun `replacing a timed sheet releases its manager without closing the replacement`() = test {
        sut.setIsAuthenticated(true)
        assertTrue(presentTimedSheet(TimedSheetType.APP_UPDATE))
        timedSheetType.value = TimedSheetType.APP_UPDATE
        runCurrent()

        sut.showSheet(Sheet.Send(SendRoute.Confirm))
        advanceUntilIdle()
        verify(timedSheetManager).dismissCurrentSheet()
        timedSheetType.value = null
        advanceUntilIdle()
        assertEquals(Sheet.Send(SendRoute.Confirm), sut.currentSheet.value)

        sut.hideSheet()
        advanceUntilIdle()
        verify(timedSheetManager, atLeastOnce()).reevaluate()
        assertTrue(presentTimedSheet(TimedSheetType.USDT))
    }

    @Test
    fun `queued scan flushes after timed sheet dismisses`() = test {
        val bolt11 = "lnbcrt1lockedtimed"
        settingsData.value = SettingsData(isPinEnabled = true)
        stubLightningScan(bolt11 = bolt11, amountSats = 500u)

        sut.setIsAuthenticated(true)
        assertTrue(presentTimedSheet(TimedSheetType.BACKUP))
        sut.setIsAuthenticated(false)
        timedSheetType.value = TimedSheetType.BACKUP
        sut.showSheet(Sheet.TimedSheet(TimedSheetType.BACKUP))
        advanceUntilIdle()

        assertTrue(sut.currentSheet.value is Sheet.TimedSheet)

        sut.onScanResult(bolt11)
        sut.setIsAuthenticated(true)
        advanceUntilIdle()

        assertTrue(sut.currentSheet.value is Sheet.TimedSheet)

        timedSheetType.value = null
        advanceUntilIdle()

        assertEquals(Sheet.Send(SendRoute.Confirm), sut.currentSheet.value)
    }

    private fun useRealTimedSheets(): UsdtTimedSheet {
        val sheet = mock<UsdtTimedSheet> {
            on { type } doReturn TimedSheetType.USDT
            on { priority } doReturn TimedSheetType.USDT.priority
        }
        whenever { sheet.shouldShow() }.thenReturn(true)
        sut.viewModelScope.cancel()
        sut = createViewModel(timedSheetManagerProvider = ::TimedSheetManager, usdtSheet = sheet)
        sut.setIsAuthenticated(true)
        return sheet
    }

    @Test
    fun `Home entry during startup authentication still shows ordinary reminders`() = test {
        settingsData.value = settingsData.value.copy(hasSeenUsdtIntro = true)
        val backupSheet = mock<BackupTimedSheet> {
            on { type } doReturn TimedSheetType.BACKUP
            on { priority } doReturn TimedSheetType.BACKUP.priority
        }
        whenever(backupSheet.shouldShow()).thenReturn(true)
        sut.viewModelScope.cancel()
        sut = createViewModel(timedSheetManagerProvider = ::TimedSheetManager, backupSheet = backupSheet)
        sut.checkTimedSheets()
        advanceTimeBy(1000)
        runCurrent()
        assertNull(sut.currentSheet.value)

        sut.setIsAuthenticated(true)
        runCurrent()
        advanceTimeBy(2100)
        runCurrent()

        assertTrue(sut.isAuthenticated.value)
        assertEquals(Sheet.TimedSheet(TimedSheetType.BACKUP), sut.currentSheet.value)
        verify(backupSheet).onShown()
    }

    @Test
    fun `a lost account asks on Home before the USDT intro, and the sheet closes once it started again`() = test {
        val loss = AccountLoss("https://dispatch.example", 1uL, AccountLossReason.DATA_LOST)
        whenever(contactRestartSheet.shouldShow()).doSuspendableAnswer {
            accountLoss.value is PaykitAccountLoss.State.Lost
        }
        useRealTimedSheets()
        accountLoss.value = PaykitAccountLoss.State.Lost(loss)
        sut.checkTimedSheets()
        advanceTimeBy(2100)
        runCurrent()
        assertEquals(Sheet.TimedSheet(TimedSheetType.CONTACT_RESTART), sut.currentSheet.value)
        verify(contactRestartSheet).onShown()

        accountLoss.value = PaykitAccountLoss.State.Running(loss)
        runCurrent()
        assertEquals(Sheet.TimedSheet(TimedSheetType.CONTACT_RESTART), sut.currentSheet.value)

        accountLoss.value = PaykitAccountLoss.State.None
        runCurrent()
        assertNull(sut.currentSheet.value)
    }

    @Test
    fun `a loss found while Home shows is asked about then, and its sheet from the settings closes as well`() = test {
        clearInvocations(timedSheetManager)
        accountLoss.value = PaykitAccountLoss.State.Lost(null)
        runCurrent()
        verify(timedSheetManager).reevaluate()

        sut.showSheet(Sheet.ContactRestart)
        advanceUntilIdle()
        assertEquals(Sheet.ContactRestart, sut.currentSheet.value)
        accountLoss.value = PaykitAccountLoss.State.None
        runCurrent()
        assertNull(sut.currentSheet.value)

        // Another sheet stays.
        accountLoss.value = PaykitAccountLoss.State.Lost(null)
        sut.showSheet(Sheet.ConnectionClosed)
        advanceUntilIdle()
        accountLoss.value = PaykitAccountLoss.State.None
        runCurrent()
        assertEquals(Sheet.ConnectionClosed, sut.currentSheet.value)
    }

    @Test
    fun `the sheet to start contact payments again closes at once where nothing is lost any more`() = test {
        sut.showSheet(Sheet.ContactRestart)
        advanceUntilIdle()

        assertNull(sut.currentSheet.value)
    }

    @Test
    fun `a watch that connects checks the timed sheets again, for the pair prompt to show on Home`() = test {
        clearInvocations(timedSheetManager)

        watchChanges.emit(Unit)
        runCurrent()

        verify(timedSheetManager).reevaluate()
    }

    @Test
    fun `pair on the prompt opens the watch sheet on the watch it offered`() = test {
        whenever(watchPairSheet.takeOfferedNodeId()).thenReturn("node")

        sut.pairPromptedWatch()

        assertEquals(Sheet.Watch(pairNodeId = "node"), sut.currentSheet.value)
    }

    @Test
    fun `unseen USDT intro retries after a scan fails without opening a sheet`() = test {
        val sheet = useRealTimedSheets()
        val finishScan = CompletableDeferred<Unit>()
        whenever(coreService.decode("invalid-payment")).doSuspendableAnswer {
            finishScan.await()
            throw AppError("Invalid payment")
        }
        sut.showScannerSheet()
        runCurrent()
        sut.checkTimedSheets()
        sut.onScannerSheetResult("invalid-payment")
        advanceTimeBy(3000)
        runCurrent()
        assertNull(sut.currentSheet.value)
        verify(sheet, never()).onShown()

        finishScan.complete(Unit)
        runCurrent()
        advanceTimeBy(2100)
        runCurrent()

        assertEquals(Sheet.TimedSheet(TimedSheetType.USDT), sut.currentSheet.value)
        verify(sheet).onShown()
    }

    @Test
    fun `unseen USDT intro waits until the scanner closes and Home settles`() = test {
        val sheet = useRealTimedSheets()
        sut.checkTimedSheets()
        advanceTimeBy(1000)
        sut.showScannerSheet()
        runCurrent()
        advanceTimeBy(3000)

        assertTrue(sut.currentSheet.value is Sheet.QrScanner)
        verify(sheet, never()).onShown()
        verify(sheet, never()).onDismissed()

        sut.hideSheet()
        runCurrent()
        advanceTimeBy(1000)
        assertNull(sut.currentSheet.value)
        verify(sheet, never()).onShown()

        advanceTimeBy(1100)
        runCurrent()
        assertEquals(Sheet.TimedSheet(TimedSheetType.USDT), sut.currentSheet.value)
        verify(sheet).onShown()
    }

    @Test
    fun `unseen USDT intro retries after scanner closes on an already resumed Home`() = test {
        val sheet = useRealTimedSheets()
        sut.showScannerSheet()
        runCurrent()
        sut.checkTimedSheets()
        advanceTimeBy(1000)
        runCurrent()

        assertTrue(sut.currentSheet.value is Sheet.QrScanner)
        verify(sheet, never()).onShown()

        sut.hideSheet()
        runCurrent()
        advanceTimeBy(1000)
        assertNull(sut.currentSheet.value)
        verify(sheet, never()).onShown()

        advanceTimeBy(1100)
        runCurrent()
        assertEquals(Sheet.TimedSheet(TimedSheetType.USDT), sut.currentSheet.value)
        verify(sheet).onShown()
    }

    @Test
    fun `scan processing and payment confirmation defer the unseen USDT intro`() = test {
        val sheet = useRealTimedSheets()
        val bolt11 = "lnbcrt1slowreminderscan"
        val finishScan = CompletableDeferred<Unit>()
        stubLightningScan(bolt11 = bolt11, amountSats = 500u)
        whenever(coreService.decode(bolt11)).doSuspendableAnswer {
            finishScan.await()
            Scanner.Lightning(lightningInvoice(bolt11, 500u))
        }

        sut.checkTimedSheets()
        sut.onScanResult(bolt11)
        advanceTimeBy(3000)
        runCurrent()

        assertNull(sut.currentSheet.value)
        verify(sheet, never()).onShown()

        finishScan.complete(Unit)
        advanceUntilIdle()
        assertEquals(Sheet.Send(SendRoute.Confirm), sut.currentSheet.value)

        sut.hideSheet()
        runCurrent()
        advanceTimeBy(2100)
        runCurrent()
        assertEquals(Sheet.TimedSheet(TimedSheetType.USDT), sut.currentSheet.value)
        verify(sheet).onShown()
    }

    @Test
    fun `queued locked scan blocks timed sheet presentation`() = test {
        sut.setIsAuthenticated(true)
        settingsData.value = SettingsData(isPinEnabled = true)
        runCurrent()
        val canShowSheet = argumentCaptor<() -> Boolean>()
        sut.checkTimedSheets()
        verify(timedSheetManager).onHomeScreenEntered(canShowSheet.capture(), any())
        assertTrue(canShowSheet.firstValue())
        sut.setIsAuthenticated(false)

        sut.onScanResult("lnbcrt1queuedreminderscan")
        runCurrent()

        assertNull(sut.currentSheet.value)
        assertFalse(canShowSheet.firstValue())
    }

    @Test
    fun `timed sheet presentation is blocked throughout another sheet transition`() = test {
        sut.setIsAuthenticated(true)
        val canShowSheet = argumentCaptor<() -> Boolean>()
        sut.checkTimedSheets()
        verify(timedSheetManager).onHomeScreenEntered(canShowSheet.capture(), any())
        assertTrue(canShowSheet.firstValue())

        sut.showSheet(Sheet.Widgets())
        runCurrent()
        assertFalse(canShowSheet.firstValue())

        sut.showScannerSheet()
        runCurrent()
        assertNull(sut.currentSheet.value)
        assertFalse(canShowSheet.firstValue())

        advanceUntilIdle()
        assertTrue(sut.currentSheet.value is Sheet.QrScanner)
        assertFalse(canShowSheet.firstValue())

        sut.hideSheet()
        runCurrent()
        assertTrue(canShowSheet.firstValue())
    }

    @Test
    fun `unseen USDT intro retries after a transaction receipt closes`() = test {
        val sheet = useRealTimedSheets()
        val receipt = NewTransactionSheetDetails(
            type = NewTransactionSheetType.ONCHAIN,
            direction = NewTransactionSheetDirection.RECEIVED,
            paymentHashOrTxId = "received-tx",
        )
        sut.checkTimedSheets()
        advanceTimeBy(1000)
        sut.showTransactionSheet(receipt)
        runCurrent()
        advanceTimeBy(2100)
        runCurrent()

        assertEquals(receipt, sut.transactionSheet.value)
        assertNull(sut.currentSheet.value)
        verify(sheet, never()).onShown()

        sut.hideNewTransactionSheet()
        runCurrent()
        advanceTimeBy(1000)
        assertNull(sut.currentSheet.value)
        verify(sheet, never()).onShown()

        advanceTimeBy(1100)
        runCurrent()
        assertEquals(Sheet.TimedSheet(TimedSheetType.USDT), sut.currentSheet.value)
        verify(sheet).onShown()
    }

    @Test
    fun `confirmation source cycling stays on bitcoin even when the contact accepts USDT`() = test {
        val bolt11 = "lnbcrt1contactfixed"
        stubLightningScan(bolt11, amountSats = 10_000u)
        setSendState(
            SendUiState(
                address = REGTEST_ADDRESS,
                decodedInvoice = lightningInvoice(bolt11, amountSats = 10_000u),
                usdtRecipient = "0x1111111111111111111111111111111111111111",
                amount = 10_000u,
                payMethod = SendMethod.ONCHAIN,
            ),
        )
        repeat(4) {
            sut.setSendEvent(SendEvent.PaymentMethodSwitch)
            advanceUntilIdle()
            assertFalse(sut.sendUiState.value.paykitUsesUsdt)
            assertEquals(if (it % 2 == 0) SendMethod.LIGHTNING else SendMethod.ONCHAIN, sut.sendUiState.value.payMethod)
        }
    }

    @Test
    fun `proven predispatch ordinary onchain failure keeps existing error handling`() = test {
        balanceState.value = BalanceState(maxSendOnchainSats = 100_000u)
        stubOnchainSend(
            address = "bcrt1quncertainordinarysend",
            sats = 1_000uL,
            result = Result.failure(OnchainSendNotDispatchedError(IllegalStateException("not dispatched"))),
        )
        setSendState(
            SendUiState(
                address = "bcrt1quncertainordinarysend",
                amount = 1_000uL,
                isAmountInputValid = true,
                payMethod = SendMethod.ONCHAIN,
                speed = TransactionSpeed.Medium,
            ),
        )
        sut.showSheet(Sheet.Send())
        advanceUntilIdle()

        confirmCurrentPayment()

        verify(toastManager).enqueue(any())
        assertNull(sut.currentSheet.value)
    }

    @Test
    fun `an onchain send with the node not running shows no node message`() = test {
        assertNoNodeMessage(NodeNotRunningError("sendOnChain", NodeLifecycleState.Stopped))
    }

    @Test
    fun `an onchain send that loses the node before dispatch shows no node message`() = test {
        assertNoNodeMessage(OnchainSendNotDispatchedError(ServiceError.NodeNotSetup()))
    }

    @Test
    fun `a node error wrapped in another error keeps its text on an onchain send`() = test {
        val failure = IllegalStateException("Wrapped failure", ServiceError.NodeNotSetup())

        assertOnchainFailureText(failure, "Wrapped failure")
    }

    private suspend fun TestScope.assertNoNodeMessage(failure: Throwable) =
        assertOnchainFailureText(failure, "Please try again")

    private suspend fun TestScope.assertOnchainFailureText(failure: Throwable, text: String) {
        val address = "bcrt1qstoppednode"
        balanceState.value = BalanceState(maxSendOnchainSats = 100_000u)
        whenever(context.getString(R.string.other__try_again)).thenReturn("Please try again")
        stubOnchainSend(address, 1_000uL, Result.failure(failure), invokeBeforeSendAttempt = false)
        setSendState(
            SendUiState(
                address = address,
                amount = 1_000uL,
                isAmountInputValid = true,
                payMethod = SendMethod.ONCHAIN,
                speed = TransactionSpeed.Medium,
            ),
        )
        sut.showSheet(Sheet.Send())
        advanceUntilIdle()

        confirmCurrentPayment()

        val toast = argumentCaptor<Toast>()
        verify(toastManager).enqueue(toast.capture())
        assertEquals(text, toast.firstValue.description)
    }

    @Test
    fun `non-contact onchain payment does not discard private endpoint`() = test {
        val address = "bcrt1qpublicpayment"
        balanceState.value = BalanceState(maxSendOnchainSats = 100_000u)
        stubSuccessfulOnchainSend(address, 1000u)
        setSendState(
            SendUiState(
                address = address,
                amount = 1000u,
                isAmountInputValid = true,
                payMethod = SendMethod.ONCHAIN,
                speed = TransactionSpeed.Medium,
            ),
        )

        confirmCurrentPayment()
    }

    @Test
    fun `max onchain send drains at the max for the newly selected speed`() = test {
        val address = "bcrt1qmaxsend"
        val cachedMax = 100_000uL
        val maxAtFast = 99_500uL
        val feeRates = FeeRates(fast = 20u, mid = 10u, slow = 5u)
        balanceState.value = BalanceState(maxSendOnchainSats = cachedMax)
        whenever {
            lightningRepo.estimateMaxSendOnchain(
                address = address,
                speed = TransactionSpeed.Fast,
                feeRates = feeRates,
            )
        }.thenReturn(Result.success(maxAtFast))
        whenever { lightningRepo.getFeeRateForSpeed(any(), anyOrNull()) }.thenReturn(Result.success(20uL))
        stubSuccessfulOnchainSend(address, maxAtFast)
        setSendState(
            SendUiState(
                address = address,
                amount = cachedMax,
                isMaxAmount = true,
                payMethod = SendMethod.ONCHAIN,
                speed = TransactionSpeed.Medium,
                feeRates = feeRates,
            ),
        )

        sut.setTransactionSpeed(TransactionSpeed.Fast)
        advanceUntilIdle()

        assertEquals(maxAtFast, sut.sendUiState.value.amount)
        assertTrue(sut.sendUiState.value.isMaxAmount)
        assertTrue(sut.sendUiState.value.isAmountInputValid)

        sut.setSendEvent(SendEvent.PayConfirmed)
        advanceUntilIdle()

        // same rates must back the max refresh and the send
        verify(lightningRepo).estimateMaxSendOnchain(
            address = address,
            speed = TransactionSpeed.Fast,
            feeRates = feeRates,
        )
        verifyOnchainSend(
            address = address,
            sats = maxAtFast,
            speed = TransactionSpeed.Fast,
            feeRates = feeRates,
            isMaxAmount = true,
        )
    }

    @Test
    fun `max refresh marks a max at the dust limit invalid`() = test {
        val address = "bcrt1qmaxdust"
        val feeRates = FeeRates(fast = 20u, mid = 10u, slow = 5u)
        balanceState.value = BalanceState(maxSendOnchainSats = 100_000uL)
        whenever {
            lightningRepo.estimateMaxSendOnchain(address = address, speed = TransactionSpeed.Fast, feeRates = feeRates)
        }.thenReturn(Result.success(Defaults.dustLimit.toULong()))
        setSendState(
            SendUiState(
                address = address,
                amount = 100_000uL,
                isAmountInputValid = true,
                isMaxAmount = true,
                payMethod = SendMethod.ONCHAIN,
                speed = TransactionSpeed.Medium,
                feeRates = feeRates,
            ),
        )

        sut.setTransactionSpeed(TransactionSpeed.Fast)
        advanceUntilIdle()

        assertEquals(Defaults.dustLimit.toULong(), sut.sendUiState.value.amount)
        assertFalse(sut.sendUiState.value.isAmountInputValid)
    }

    @Test
    fun `onchain send below the max is not a drain`() = test {
        val address = "bcrt1qbelowmax"
        val amount = 50_000uL
        val feeRates = FeeRates(fast = 20u, mid = 10u, slow = 5u)
        balanceState.value = BalanceState(maxSendOnchainSats = 100_000uL)
        whenever {
            lightningRepo.estimateMaxSendOnchain(
                address = address,
                speed = TransactionSpeed.Fast,
                feeRates = feeRates,
            )
        }.thenReturn(Result.success(99_500uL))
        whenever { lightningRepo.getFeeRateForSpeed(any(), anyOrNull()) }.thenReturn(Result.success(20uL))
        stubSuccessfulOnchainSend(address, amount)
        setSendState(
            SendUiState(
                address = address,
                amount = amount,
                payMethod = SendMethod.ONCHAIN,
                speed = TransactionSpeed.Medium,
                feeRates = feeRates,
            ),
        )

        sut.setTransactionSpeed(TransactionSpeed.Fast)
        advanceUntilIdle()

        assertEquals(amount, sut.sendUiState.value.amount)
        assertFalse(sut.sendUiState.value.isMaxAmount)

        sut.setSendEvent(SendEvent.PayConfirmed)
        advanceUntilIdle()

        verifyOnchainSend(
            address = address,
            sats = amount,
            speed = TransactionSpeed.Fast,
            feeRates = feeRates,
            isMaxAmount = false,
        )
    }

    @Test
    fun `exact onchain amount above the max at the selected speed is not lowered into a drain`() = test {
        val address = "bcrt1qexactamount"
        val requested = 99_800uL
        val feeRates = FeeRates(fast = 20u, mid = 10u, slow = 5u)
        balanceState.value = BalanceState(maxSendOnchainSats = 100_000uL)
        whenever {
            lightningRepo.estimateMaxSendOnchain(address = address, speed = TransactionSpeed.Fast, feeRates = feeRates)
        }.thenReturn(Result.success(99_500uL))
        whenever { lightningRepo.getFeeRateForSpeed(any(), anyOrNull()) }.thenReturn(Result.success(20uL))
        whenever(formatMoneyValue(any())).thenReturn("300 sats")
        setSendState(
            SendUiState(
                address = address,
                amount = requested,
                isAmountInputValid = true,
                payMethod = SendMethod.ONCHAIN,
                speed = TransactionSpeed.Medium,
                feeRates = feeRates,
            ),
        )

        sut.setTransactionSpeed(TransactionSpeed.Fast)
        advanceUntilIdle()

        assertEquals(requested, sut.sendUiState.value.amount)
        assertFalse(sut.sendUiState.value.isMaxAmount)
        assertFalse(sut.sendUiState.value.isAmountInputValid)
        val toastCaptor = argumentCaptor<Toast>()
        verify(toastManager, atLeastOnce()).enqueue(toastCaptor.capture())
        assertTrue(toastCaptor.allValues.any { it.testTag == "InsufficientSavingsToast" })
    }

    @Test
    fun `max tap marks an onchain send as max until the amount is edited`() = test {
        val amount = 100_000uL
        balanceState.value = BalanceState(maxSendOnchainSats = amount)
        setSendState(
            SendUiState(
                address = "bcrt1qmaxtap",
                payMethod = SendMethod.ONCHAIN,
            ),
        )

        sut.setSendEvent(SendEvent.AmountMax(amount))
        sut.setSendEvent(SendEvent.AmountChange(amount))
        advanceUntilIdle()

        assertEquals(amount, sut.sendUiState.value.amount)
        assertTrue(sut.sendUiState.value.isMaxAmount)

        sut.setSendEvent(SendEvent.AmountChange(1_000uL))
        advanceUntilIdle()

        assertFalse(sut.sendUiState.value.isMaxAmount)
    }

    @Test
    fun `max onchain send pays the exact amount when the max cannot be estimated`() = test {
        val address = "bcrt1qmaxsendfailure"
        val cachedMax = 100_000uL
        val feeRates = FeeRates(fast = 20u, mid = 10u, slow = 5u)
        balanceState.value = BalanceState(maxSendOnchainSats = cachedMax)
        whenever {
            lightningRepo.estimateMaxSendOnchain(
                address = address,
                speed = TransactionSpeed.Fast,
                feeRates = feeRates,
            )
        }.thenReturn(Result.failure(AppError("no estimate")))
        whenever { lightningRepo.getFeeRateForSpeed(any(), anyOrNull()) }.thenReturn(Result.success(20uL))
        stubSuccessfulOnchainSend(address, cachedMax)
        setSendState(
            SendUiState(
                address = address,
                amount = cachedMax,
                isMaxAmount = true,
                payMethod = SendMethod.ONCHAIN,
                speed = TransactionSpeed.Medium,
                feeRates = feeRates,
            ),
        )

        sut.setTransactionSpeed(TransactionSpeed.Fast)
        advanceUntilIdle()

        assertEquals(cachedMax, sut.sendUiState.value.amount)
        assertFalse(sut.sendUiState.value.isMaxAmount)

        sut.setSendEvent(SendEvent.PayConfirmed)
        advanceUntilIdle()

        verifyOnchainSend(
            address = address,
            sats = cachedMax,
            speed = TransactionSpeed.Fast,
            feeRates = feeRates,
            isMaxAmount = false,
        )
    }

    @Test
    fun `onchain send confirmed during a max refresh keeps the confirmed amount`() = test {
        val address = "bcrt1qmaxsendrace"
        val cachedMax = 100_000uL
        val maxAtFast = 99_500uL
        val feeRates = FeeRates(fast = 20u, mid = 10u, slow = 5u)
        val finishEstimate = CompletableDeferred<Unit>()
        balanceState.value = BalanceState(maxSendOnchainSats = cachedMax)
        whenever {
            lightningRepo.estimateMaxSendOnchain(
                address = address,
                speed = TransactionSpeed.Fast,
                feeRates = feeRates,
            )
        }.doSuspendableAnswer {
            finishEstimate.await()
            Result.success(maxAtFast)
        }
        whenever { lightningRepo.getFeeRateForSpeed(any(), anyOrNull()) }.thenReturn(Result.success(20uL))
        stubSuccessfulOnchainSend(address, cachedMax)
        setSendState(
            SendUiState(
                address = address,
                amount = cachedMax,
                isMaxAmount = true,
                payMethod = SendMethod.ONCHAIN,
                speed = TransactionSpeed.Medium,
                feeRates = feeRates,
            ),
        )

        sut.setTransactionSpeed(TransactionSpeed.Fast)
        sut.setSendEvent(SendEvent.PayConfirmed)
        advanceUntilIdle()
        finishEstimate.complete(Unit)
        advanceUntilIdle()

        // the repo rechecks the max after its sync, so the flag alone does not drain
        verifyOnchainSend(
            address = address,
            sats = cachedMax,
            speed = TransactionSpeed.Fast,
            feeRates = feeRates,
            isMaxAmount = true,
        )
    }

    @Test
    fun `max refresh does not change the amount after switching to lightning`() = test {
        val address = "bcrt1qmaxsendswitch"
        val amount = 100_000uL
        val feeRates = FeeRates(fast = 20u, mid = 10u, slow = 5u)
        val finishEstimate = CompletableDeferred<Unit>()
        balanceState.value = BalanceState(maxSendOnchainSats = amount)
        whenever {
            lightningRepo.estimateMaxSendOnchain(
                address = address,
                speed = TransactionSpeed.Fast,
                feeRates = feeRates,
            )
        }.doSuspendableAnswer {
            finishEstimate.await()
            Result.success(99_500uL)
        }
        whenever { lightningRepo.getFeeRateForSpeed(any(), anyOrNull()) }.thenReturn(Result.success(20uL))
        setSendState(
            SendUiState(
                address = address,
                amount = amount,
                payMethod = SendMethod.ONCHAIN,
                speed = TransactionSpeed.Medium,
                feeRates = feeRates,
            ),
        )

        sut.setTransactionSpeed(TransactionSpeed.Fast)
        advanceUntilIdle()
        sut.switchToLightning()
        advanceUntilIdle()
        finishEstimate.complete(Unit)
        advanceUntilIdle()

        assertEquals(SendMethod.LIGHTNING, sut.sendUiState.value.payMethod)
        assertEquals(amount, sut.sendUiState.value.amount)
        assertFalse(sut.sendUiState.value.isMaxAmount)
    }

    @Test
    fun `switching to lightning clears max when the invoice amount replaces it`() = test {
        val bolt11 = "lnbcrt1maxswitch"
        balanceState.value = BalanceState(maxSendOnchainSats = 100_000uL)
        setSendState(
            SendUiState(
                address = REGTEST_ADDRESS,
                decodedInvoice = lightningInvoice(bolt11, amountSats = 10_000u),
                amount = 100_000uL,
                isMaxAmount = true,
                payMethod = SendMethod.ONCHAIN,
            ),
        )

        sut.switchToLightning()
        advanceUntilIdle()

        assertEquals(SendMethod.LIGHTNING, sut.sendUiState.value.payMethod)
        assertEquals(10_000uL, sut.sendUiState.value.amount)
        assertFalse(sut.sendUiState.value.isMaxAmount)
    }

    @Test
    fun `returning to savings keeps the invoice amount that replaced max on spending`() = test {
        val feeRates = FeeRates(fast = 20u, mid = 10u, slow = 5u)
        balanceState.value = BalanceState(maxSendOnchainSats = 99_000uL, maxSendLightningSats = 100_000uL)
        whenever(lightningRepo.estimateMaxSendOnchain(anyOrNull(), anyOrNull(), anyOrNull()))
            .thenReturn(Result.success(99_000uL))
        setSendState(
            SendUiState(
                address = REGTEST_ADDRESS,
                decodedInvoice = lightningInvoice("lnbcrt1maxfixed", amountSats = 10_000u),
                amount = 99_000uL,
                isAmountInputValid = true,
                isMaxAmount = true,
                payMethod = SendMethod.ONCHAIN,
                speed = TransactionSpeed.Medium,
                feeRates = feeRates,
            ),
        )

        sut.setSendEvent(SendEvent.PaymentMethodSelect(SendFundingSource.Spending))
        advanceUntilIdle()

        assertEquals(10_000uL, sut.sendUiState.value.amount)
        assertFalse(sut.sendUiState.value.isMaxAmount)

        sut.setSendEvent(SendEvent.PaymentMethodSelect(SendFundingSource.Savings))
        advanceUntilIdle()

        assertEquals(SendMethod.ONCHAIN, sut.sendUiState.value.payMethod)
        assertEquals(10_000uL, sut.sendUiState.value.amount)
        assertFalse(sut.sendUiState.value.isMaxAmount)
        assertTrue(sut.sendUiState.value.isAmountInputValid)
    }

    @Test
    fun `selecting savings keeps a max the selected speed affords above the cached max`() = test {
        val address = "bcrt1qmaxsavings"
        val maxAtSlow = 100_100uL
        val feeRates = FeeRates(fast = 20u, mid = 10u, slow = 5u)
        balanceState.value = BalanceState(maxSendOnchainSats = 100_000uL, maxSendLightningSats = 200_000uL)
        whenever(
            lightningRepo.estimateMaxSendOnchain(address = address, speed = TransactionSpeed.Slow, feeRates = feeRates)
        ).thenReturn(Result.success(maxAtSlow))
        setSendState(
            SendUiState(
                address = address,
                isUnified = true,
                amount = maxAtSlow,
                isAmountInputValid = true,
                isMaxAmount = true,
                payMethod = SendMethod.ONCHAIN,
                speed = TransactionSpeed.Slow,
                feeRates = feeRates,
            ),
        )

        sut.setSendEvent(SendEvent.PaymentMethodSelect(SendFundingSource.Spending))
        advanceUntilIdle()
        sut.setSendEvent(SendEvent.PaymentMethodSelect(SendFundingSource.Savings))
        advanceUntilIdle()

        assertEquals(SendMethod.ONCHAIN, sut.sendUiState.value.payMethod)
        assertEquals(maxAtSlow, sut.sendUiState.value.amount)
        assertTrue(sut.sendUiState.value.isMaxAmount)
        assertTrue(sut.sendUiState.value.isAmountInputValid)
    }

    @Test
    fun `selecting savings marks an exact amount above the selected speed max invalid`() = test {
        val address = "bcrt1qexactsavings"
        val requested = 99_800uL
        val feeRates = FeeRates(fast = 20u, mid = 10u, slow = 5u)
        balanceState.value = BalanceState(maxSendOnchainSats = 100_000uL, maxSendLightningSats = 200_000uL)
        whenever(
            lightningRepo.estimateMaxSendOnchain(address = address, speed = TransactionSpeed.Fast, feeRates = feeRates)
        ).thenReturn(Result.success(99_500uL))
        whenever(formatMoneyValue(any())).thenReturn("300 sats")
        setSendState(
            SendUiState(
                address = address,
                isUnified = true,
                amount = requested,
                payMethod = SendMethod.LIGHTNING,
                speed = TransactionSpeed.Fast,
                feeRates = feeRates,
            ),
        )

        sut.setSendEvent(SendEvent.PaymentMethodSelect(SendFundingSource.Savings))
        advanceUntilIdle()

        assertEquals(SendMethod.ONCHAIN, sut.sendUiState.value.payMethod)
        assertEquals(requested, sut.sendUiState.value.amount)
        assertFalse(sut.sendUiState.value.isAmountInputValid)
    }

    @Test
    fun `selecting savings checks the cached max when the selected speed max cannot be estimated`() = test {
        val address = "bcrt1qsavingsnoestimate"
        val feeRates = FeeRates(fast = 20u, mid = 10u, slow = 5u)
        balanceState.value = BalanceState(maxSendOnchainSats = 100_000uL)
        whenever(
            lightningRepo.estimateMaxSendOnchain(
                address = address,
                speed = TransactionSpeed.Medium,
                feeRates = feeRates,
            )
        ).thenReturn(Result.failure(AppError("no estimate")))
        setSendState(
            SendUiState(
                address = address,
                isUnified = true,
                amount = 50_000uL,
                payMethod = SendMethod.LIGHTNING,
                speed = TransactionSpeed.Medium,
                feeRates = feeRates,
            ),
        )

        sut.setSendEvent(SendEvent.PaymentMethodSelect(SendFundingSource.Savings))
        advanceUntilIdle()

        assertEquals(SendMethod.ONCHAIN, sut.sendUiState.value.payMethod)
        assertTrue(sut.sendUiState.value.isAmountInputValid)
    }

    @Test
    fun `max refresh does not restore the amount after it was edited`() = test {
        val address = "bcrt1qmaxsendedited"
        val cachedMax = 100_000uL
        val feeRates = FeeRates(fast = 20u, mid = 10u, slow = 5u)
        val finishEstimate = CompletableDeferred<Unit>()
        balanceState.value = BalanceState(maxSendOnchainSats = cachedMax)
        whenever {
            lightningRepo.estimateMaxSendOnchain(
                address = address,
                speed = TransactionSpeed.Fast,
                feeRates = feeRates,
            )
        }.doSuspendableAnswer {
            finishEstimate.await()
            Result.success(99_500uL)
        }
        whenever { lightningRepo.getFeeRateForSpeed(any(), anyOrNull()) }.thenReturn(Result.success(20uL))
        setSendState(
            SendUiState(
                address = address,
                amount = cachedMax,
                isMaxAmount = true,
                payMethod = SendMethod.ONCHAIN,
                speed = TransactionSpeed.Medium,
                feeRates = feeRates,
            ),
        )

        sut.setTransactionSpeed(TransactionSpeed.Fast)
        sut.setSendEvent(SendEvent.AmountChange(1_000uL))
        advanceUntilIdle()
        finishEstimate.complete(Unit)
        advanceUntilIdle()

        assertEquals(1_000uL, sut.sendUiState.value.amount)
        assertFalse(sut.sendUiState.value.isMaxAmount)
    }

    @Test
    fun `hardware max send keeps its available amount and skips the onchain max estimate`() = test {
        val available = 50_000uL
        hwWallets.value = persistentListOf(hardwareWallet(fundingBalanceSats = available))
        whenever { hwWalletRepo.maxSpendableFunding(any(), any(), any()) }.thenReturn(Result.success(available))
        balanceState.value = BalanceState(maxSendOnchainSats = 100_000uL)
        setSendState(
            SendUiState(
                address = REGTEST_ADDRESS,
                amount = available,
                isAmountInputValid = true,
                isMaxAmount = true,
                hardwareWalletId = HARDWARE_WALLET_ID,
                hardwareWalletName = "Trezor",
                hardwareAvailableSats = available,
                payMethod = SendMethod.ONCHAIN,
                speed = TransactionSpeed.Medium,
                feeRates = FeeRates(fast = 20u, mid = 10u, slow = 5u),
            ),
        )

        sut.setTransactionSpeed(TransactionSpeed.Fast)
        advanceUntilIdle()

        assertEquals(available, sut.sendUiState.value.amount)
        assertEquals(available, sut.sendUiState.value.hardwareAvailableSats)
        assertTrue(sut.sendUiState.value.isMaxAmount)
        verify(lightningRepo, never()).estimateMaxSendOnchain(anyOrNull(), anyOrNull(), anyOrNull())
    }

    @Test
    fun `rejected onchain send opens unresolved state without a success transaction`() = test {
        val address = "bcrt1qrejected"
        val txid = "ab".repeat(32)
        balanceState.value = BalanceState(maxSendOnchainSats = 100_000u)
        stubOnchainSend(address, 1_000u, Result.success(OnchainSendOutcome.Rejected(txid, "broadcast refused")))
        setSendState(
            SendUiState(
                address = address,
                amount = 1_000u,
                isAmountInputValid = true,
                payMethod = SendMethod.ONCHAIN,
            )
        )

        sut.sendEffect.test {
            confirmCurrentPayment()
            assertEquals(
                SendEffect.NavigateToPending(txid, 1_000, false, isOnchain = true, refusalReason = "broadcast refused"),
                awaitItem()
            )
        }
        assertNull(sut.successSendUiState.value.paymentHashOrTxId)
    }

    @Test
    fun `unknown onchain send opens unresolved state without a success transaction`() = test {
        val address = "bcrt1qunknown"
        val txid = "cd".repeat(32)
        balanceState.value = BalanceState(maxSendOnchainSats = 100_000u)
        stubOnchainSend(address, 1_000u, Result.success(OnchainSendOutcome.Unknown(txid)))
        setSendState(
            SendUiState(
                address = address,
                amount = 1_000u,
                isAmountInputValid = true,
                payMethod = SendMethod.ONCHAIN,
            )
        )

        sut.sendEffect.test {
            confirmCurrentPayment()
            assertEquals(SendEffect.NavigateToPending(txid, 1_000, false, isOnchain = true), awaitItem())
        }
        assertNull(sut.successSendUiState.value.paymentHashOrTxId)
    }

    @Test
    fun `send-all Success uses accepted prepared recipient amount`() = test {
        val address = "bcrt1qmaxrecipient"
        val txid = "ab".repeat(32)
        balanceState.value = BalanceState(maxSendOnchainSats = 1_000uL)
        stubOnchainSend(address, 1_000uL, Result.success(OnchainSendOutcome.Accepted(txid, 900uL)))
        setSendState(
            SendUiState(
                address = address,
                amount = 1_000uL,
                isAmountInputValid = true,
                payMethod = SendMethod.ONCHAIN,
            )
        )
        sut.sendEffect.test {
            confirmCurrentPayment()
            awaitItem()
        }
        assertEquals(txid, sut.successSendUiState.value.paymentHashOrTxId)
        assertEquals(900L, sut.successSendUiState.value.sats)
    }

    @Test
    fun `generic outer error after ordinary send remains unresolved`() = test {
        val address = "bcrt1qoutererror"
        balanceState.value = BalanceState(maxSendOnchainSats = 100_000u)
        stubOnchainSend(address, 1_000u, Result.failure(IllegalStateException("outcome unknown")))
        setSendState(
            SendUiState(
                address = address,
                amount = 1_000u,
                isAmountInputValid = true,
                payMethod = SendMethod.ONCHAIN,
            )
        )

        sut.sendEffect.test {
            confirmCurrentPayment()
            assertEquals(SendEffect.NavigateToPending("", 1_000, false, isOnchain = true), awaitItem())
        }
        assertNull(sut.successSendUiState.value.paymentHashOrTxId)
    }

    @Test
    fun `ordinary send pays the fee rates shown on confirm`() = test {
        val address = "bcrt1qconfirmedrates"
        val confirmedRates = FeeRates(fast = 5u, mid = 3u, slow = 1u)
        balanceState.value = BalanceState(maxSendOnchainSats = 100_000u)
        stubSuccessfulOnchainSend(address, 1_000u)
        setSendState(
            SendUiState(
                address = address,
                amount = 1_000u,
                isAmountInputValid = true,
                payMethod = SendMethod.ONCHAIN,
                speed = TransactionSpeed.Medium,
                feeRates = confirmedRates,
            )
        )

        confirmCurrentPayment()

        verify(lightningRepo).sendOnChain(
            address = eq(address),
            sats = eq(1_000uL),
            speed = eq(TransactionSpeed.Medium),
            utxosToSpend = anyOrNull(),
            feeRates = eq(confirmedRates),
            isTransfer = any(),
            channelId = anyOrNull(),
            isMaxAmount = any(),
            tags = any(),
            beforeSendAttempt = any(),
            onBroadcast = any(),
            requestId = anyOrNull(),
            orderId = anyOrNull(),
            transferContext = anyOrNull(),
            payerIdentity = anyOrNull(),
            paymentDeadlineAt = anyOrNull(),
            contactPublicKey = anyOrNull(),
            approvedMiningFeeSats = anyOrNull(),
            reviewHigherFee = anyOrNull(),
            recheckBeforeSubmission = any(),
            onPrepared = any(),
            paykitAttemptId = anyOrNull(),
        )
    }

    @Test
    fun `blocked ordinary payment never reports an earlier accepted send as its success`() = test {
        val address = "bcrt1qreopened"
        val txid = "ef".repeat(32)
        val previous = OnchainSendAttempt(
            walletId = WalletScope.default,
            attemptId = "attempt-1",
            requestId = null,
            orderId = null,
            address = address,
            amountSats = 1_000uL,
            isMaxAmount = false,
            feeRateSatsPerVByte = 1uL,
            isTransfer = false,
            channelId = null,
            tags = emptyList(),
            evidence = OnchainSendEvidence.Accepted,
            txid = txid,
            candidateTxids = listOf(txid),
            originalInputs = listOf(to.bitkit.repositories.OnchainSendInput("11".repeat(32), 0u)),
        )
        balanceState.value = BalanceState(maxSendOnchainSats = 100_000u)
        setSendState(
            SendUiState(
                address = "bcrt1qdifferentrecipient",
                amount = 2_000u,
                isAmountInputValid = true,
                payMethod = SendMethod.ONCHAIN,
            )
        )
        stubOnchainSend("bcrt1qdifferentrecipient", 2_000u, Result.failure(OnchainSendBlockedError(previous)))
        whenever(lightningRepo.completeAcceptedOrdinaryFollowup(txid))
            .doSuspendableAnswer { Unit }

        sut.sendEffect.test {
            confirmCurrentPayment()
            expectNoEvents()
        }
        assertNull(sut.successSendUiState.value.paymentHashOrTxId)
        verify(lightningRepo).completeAcceptedOrdinaryFollowup(txid)
    }

    @Test
    fun `completed original transfer opens its funded order without another send`() = test {
        val txid = "ab".repeat(32)
        val original = OnchainSendAttempt(
            walletId = WalletScope.default, attemptId = "original-funding", requestId = null,
            orderId = "original-order", address = "bcrt1qoriginalorder", amountSats = 1_000uL,
            isMaxAmount = false, feeRateSatsPerVByte = 2uL, isTransfer = true,
            channelId = null, tags = emptyList(), evidence = OnchainSendEvidence.Observed,
            txid = txid, localFollowupComplete = true,
            transferContext = to.bitkit.repositories.OnchainTransferContext(1_200uL, 20_000uL),
        )
        sut.mainScreenEffect.test {
            whenever(lightningRepo.currentOnchainSendAttempt()).thenReturn(original.copy(localFollowupComplete = false))
            sut.onRecoveredTransfer(original)
            advanceUntilIdle()
            expectNoEvents()
            whenever(lightningRepo.currentOnchainSendAttempt()).thenReturn(original.copy(orderId = "different-order"))
            sut.onRecoveredTransfer(original)
            advanceUntilIdle()
            expectNoEvents()
            whenever(lightningRepo.currentOnchainSendAttempt()).thenReturn(original)
            sut.onRecoveredTransfer(original)
            advanceUntilIdle()
            assertEquals(MainScreenEffect.Navigate(Routes.ChannelDetail("original-order")), awaitItem())
        }
        assertNull(sut.successSendUiState.value.paymentHashOrTxId)
    }

    @Test
    fun `completed original spark funding closes payment pending and hands the deposit to spark`() = test {
        val original = OnchainSendAttempt(
            walletId = WalletScope.default, attemptId = "original-spark-funding", requestId = null,
            orderId = null, address = "bcrt1qspark", amountSats = 1_000uL,
            isMaxAmount = false, feeRateSatsPerVByte = 2uL, isTransfer = true,
            channelId = null, tags = emptyList(), evidence = OnchainSendEvidence.Observed,
            txid = "ab".repeat(32), localFollowupComplete = true,
        )
        sut.showPendingTransfer(original.copy(localFollowupComplete = false))
        whenever(lightningRepo.currentOnchainSendAttempt()).thenReturn(original)

        sut.mainScreenEffect.test {
            sut.onRecoveredTransfer(original)
            advanceUntilIdle()

            assertEquals(MainScreenEffect.Navigate(Routes.Home, clearStack = true), expectMostRecentItem())
        }
        assertNull(sut.currentSheet.value)
        verify(lightningRepo).followRecoveredSparkFunding(original)
    }

    @Test
    fun `a recovered spark funding the funding screen settles only closes payment pending`() = test {
        val original = OnchainSendAttempt(
            walletId = WalletScope.default, attemptId = "original-spark-funding", requestId = null,
            orderId = null, address = "bcrt1qspark", amountSats = 1_000uL,
            isMaxAmount = false, feeRateSatsPerVByte = 2uL, isTransfer = true,
            channelId = null, tags = emptyList(), evidence = OnchainSendEvidence.Observed,
            txid = "ab".repeat(32), localFollowupComplete = true,
        )
        sut.showPendingTransfer(original.copy(localFollowupComplete = false))
        whenever(lightningRepo.currentOnchainSendAttempt()).thenReturn(original)
        whenever(lightningRepo.isFundingFollowedOnScreen("original-spark-funding")).thenReturn(true)

        sut.mainScreenEffect.test {
            sut.onRecoveredTransfer(original)
            advanceUntilIdle()

            expectNoEvents()
        }
        assertNull(sut.currentSheet.value)
        verify(lightningRepo, never()).followRecoveredSparkFunding(any())
    }

    @Test
    fun `retry fee approval works without USD rate and keeps the Bitcoin fee warning`() = test {
        val original = OnchainSendAttempt(
            walletId = WalletScope.default, attemptId = "original", requestId = null, orderId = null,
            address = "bcrt1qoriginal", amountSats = 1_000uL, isMaxAmount = false,
            feeRateSatsPerVByte = 1uL, isTransfer = false, channelId = null, tags = emptyList(),
            evidence = OnchainSendEvidence.Unknown,
        )
        val receipt = to.bitkit.repositories.OnchainPreparedReceipt(
            txid = "ab".repeat(32),
            inputs = emptyList(),
            address = original.address,
            amountSats = original.amountSats,
            feeRateSatsPerVByte = 2uL,
            miningFeeSats = 600uL,
        )
        whenever(currencyRepo.convertSatsToFiat(any(), anyOrNull()))
            .thenReturn(Result.failure(Exception("USD unavailable")))
        whenever(lightningRepo.retryOriginalOnchainSend(any(), any(), any(), anyOrNull(), any(), any()))
            .doSuspendableAnswer { invocation ->
                val approve = invocation.getArgument<suspend (to.bitkit.repositories.OnchainPreparedReceipt) -> Unit>(4)
                runCatching {
                    approve(receipt)
                    OnchainSendOutcome.Unknown(receipt.txid)
                }
            }
        var approved = false
        val result = sut.retryOriginalOnchainSend(original, 2uL) { prepared, warnings ->
            assertEquals(receipt, prepared)
            assertEquals(listOf(SanityWarning.FEE_OVER_HALF_VALUE), warnings)
            approved = true
        }
        assertTrue(result.isSuccess)
        assertTrue(approved)
    }

    @Test
    fun `a Spark funding tried again makes the balance forget Spark's part right before it goes out`() = test {
        val funding = OnchainSendAttempt(
            walletId = WalletScope.default,
            attemptId = "spark-funding",
            requestId = null,
            orderId = null,
            address = "bcrt1qspark",
            amountSats = 50_000uL,
            isMaxAmount = false,
            feeRateSatsPerVByte = 1uL,
            isTransfer = true,
            channelId = null,
            tags = emptyList(),
            evidence = OnchainSendEvidence.Unknown,
        )
        val receipt = to.bitkit.repositories.OnchainPreparedReceipt(
            txid = "ab".repeat(32),
            inputs = emptyList(),
            address = funding.address,
            amountSats = funding.amountSats,
            feeRateSatsPerVByte = 2uL,
            miningFeeSats = 600uL,
        )
        whenever(currencyRepo.convertSatsToFiat(any(), anyOrNull()))
            .thenReturn(Result.failure(Exception("USD unavailable")))
        whenever { paykitSavingsRetry.submissionCheck(funding) }.thenReturn {}
        var isWritten = false
        whenever(lightningRepo.retryOriginalOnchainSend(any(), any(), any(), anyOrNull(), any(), any()))
            .doSuspendableAnswer { invocation ->
                invocation.getArgument<suspend (to.bitkit.repositories.OnchainPreparedReceipt) -> Unit>(4)(receipt)
                invocation.getArgument<suspend (OnchainSendAttempt) -> Unit>(5)(funding)
                verify(walletRepo, never()).beginSparkMove()
                if (!isWritten) return@doSuspendableAnswer Result.failure(AppError("disk"))
                invocation.getArgument<suspend () -> Unit>(3)()
                // By now it is dispatched.
                verify(walletRepo).beginSparkMove()
                verify(walletRepo, never()).endSparkMove()
                throw CancellationException("The screen closed")
            }

        assertFailsWith<CancellationException> {
            sut.retryOriginalOnchainSend(funding, 2uL) { _, _ -> throw CancellationException("Not approved") }
        }
        assertTrue(sut.retryOriginalOnchainSend(funding, 2uL).isFailure)
        verify(walletRepo, never()).beginSparkMove()
        verify(walletRepo, never()).endSparkMove()

        isWritten = true
        assertFailsWith<CancellationException> { sut.retryOriginalOnchainSend(funding, 2uL) }
        verify(walletRepo).endSparkMove()
    }

    @Test
    fun `send pending pays a Spark exit's funding again only while the exit asks for it`() = test {
        val original = OnchainSendAttempt(
            walletId = WalletScope.default, attemptId = "exit-funding", requestId = null, orderId = null,
            address = "bcrt1qexitfunding", amountSats = 5_000uL, isMaxAmount = false,
            feeRateSatsPerVByte = 1uL, isTransfer = false, channelId = null, tags = emptyList(),
            evidence = OnchainSendEvidence.Unknown,
        )
        var dispatched = 0
        whenever(lightningRepo.retryOriginalOnchainSend(any(), any(), any(), anyOrNull(), any(), any()))
            .doSuspendableAnswer { invocation ->
                val authorize = invocation.getArgument<suspend (OnchainSendAttempt) -> Unit>(5)
                runCatching {
                    authorize(original)
                    dispatched++
                    OnchainSendOutcome.Accepted("ab".repeat(32))
                }
            }

        assertTrue(sut.retryOriginalOnchainSend(original, 2uL).isSuccess)
        verify(sparkExitRepo).authorizePayAgain(original)
        whenever(sparkExitRepo.authorizePayAgain(any())).thenThrow(IllegalStateException("funded"))
        assertTrue(sut.retryOriginalOnchainSend(original, 2uL).isFailure)
        assertEquals(1, dispatched, "Paid again once the exit no longer asked")
        verify(walletRepo, never()).beginSparkMove()
    }

    @Test
    fun `send pending checks a Paykit request once more right before its payment goes out again`() = test {
        val original = OnchainSendAttempt(
            walletId = WalletScope.default, attemptId = "paykit", requestId = null, orderId = null,
            address = "bcrt1qrequest", amountSats = 5_000uL, isMaxAmount = false,
            feeRateSatsPerVByte = 1uL, isTransfer = false, channelId = null, tags = emptyList(),
            evidence = OnchainSendEvidence.Unknown,
        )
        val ended = OnchainSendBlockedError(original)
        whenever { paykitSavingsRetry.submissionCheck(original) }.thenReturn { throw ended }
        whenever(lightningRepo.retryOriginalOnchainSend(any(), any(), any(), any(), any(), any()))
            .doSuspendableAnswer { invocation ->
                val recheck = invocation.getArgument<suspend () -> Unit>(3)
                runCatching {
                    recheck()
                    OnchainSendOutcome.Accepted("ab".repeat(32))
                }
            }

        assertEquals(ended, sut.retryOriginalOnchainSend(original, 2uL).exceptionOrNull())
    }

    @Test
    fun `recovery of a Blocktank order shows the sheet and broadcasts nothing`() = test {
        val order = to.bitkit.ext.mockOrder().copy(
            orderExpiresAt = (Clock.System.now() + 60.seconds).toString(),
        )
        val original = OnchainSendAttempt(
            walletId = WalletScope.default,
            attemptId = "original-order-attempt",
            transferContext = to.bitkit.repositories.OnchainTransferContext(
                1_200uL,
                100_000uL,
                order.clientBalanceSat,
                order.feeSat,
            ),
            requestId = null,
            orderId = order.id,
            address = requireNotNull(order.payment?.onchain?.address),
            amountSats = order.feeSat,
            isMaxAmount = false,
            feeRateSatsPerVByte = 1uL,
            isTransfer = true,
            channelId = null,
            tags = emptyList(),
            evidence = OnchainSendEvidence.Unknown,
        )
        assertTrue(sut.retryOriginalOnchainSend(original, 2uL).isFailure)

        verify(lightningRepo, never()).retryOriginalOnchainSend(any(), any(), any(), anyOrNull(), any(), any())
        assertEquals(Sheet.TransferUnavailable, sut.currentSheet.value)
    }

    @Test
    fun `spark send that settled before the watch started completes without pending`() = test {
        val bolt11 = "lnbcrt1sparktospark"
        val paymentHash = "spark_hash"
        balanceState.value = BalanceState(maxSendLightningSats = 100_000u)
        whenever(lightningRepo.payInvoice(bolt11 = bolt11, sats = null)).thenReturn(Result.success(paymentHash))
        whenever(lightningRepo.settledSparkSendEvent(eq(paymentHash), any())).thenReturn(
            Event.PaymentSuccessful(
                paymentId = paymentHash,
                paymentHash = paymentHash,
                paymentPreimage = "preimage",
                feePaidMsat = 0uL,
            ),
        )
        setSendState(
            SendUiState(
                address = bolt11,
                amount = 1000u,
                payMethod = SendMethod.LIGHTNING,
                decodedInvoice = lightningInvoice(bolt11, amountSats = 1000u),
            ),
        )

        sut.setSendEvent(SendEvent.PayConfirmed)
        advanceTimeBy(LightningRepo.SEND_LN_TIMEOUT.inWholeMilliseconds + 1_000)
        runCurrent()

        verify(pendingPaymentRepo, never()).track(paymentHash)
    }

    @Test
    fun `a payment's success event shows it as sent while it is still looked up`() = test {
        val bolt11 = "lnbcrt1eventbeforelookup"
        val paymentHash = "node_hash"
        payWithLookUp(bolt11, paymentHash) { awaitCancellation() }

        sut.sendEffect.test {
            sut.setSendEvent(SendEvent.PayConfirmed)
            runCurrent()
            emitNodeEvent(paymentSuccessful(paymentHash))
            runCurrent()

            assertEquals(SendEffect.PaymentSuccess, awaitItem())
        }
    }

    // The event can be an earlier attempt's, after which the node paid the invoice all the same.
    @Test
    fun `a payment's failure event isn't shown before its look-up says that it wasn't paid`() = test {
        val bolt11 = "lnbcrt1failurebeforelookup"
        val paymentHash = "node_hash"
        val lookUp = CompletableDeferred<Event?>()
        whenever { lightningRepo.canStillPay(paymentHash) }.thenReturn(true)
        payWithLookUp(bolt11, paymentHash) { lookUp.await() }

        sut.sendEffect.test {
            sut.setSendEvent(SendEvent.PayConfirmed)
            runCurrent()
            emitNodeEvent(Event.PaymentFailed(paymentHash, paymentHash, PaymentFailureReason.RETRIES_EXHAUSTED))
            runCurrent()
            expectNoEvents()
            lookUp.complete(paymentSuccessful(paymentHash))
            runCurrent()

            assertEquals(SendEffect.PaymentSuccess, awaitItem())
        }
    }

    @Test
    fun `a payment that failed shows its reason while it is still looked up`() = test {
        val bolt11 = "lnbcrt1failurewithoutanswer"
        val paymentHash = "node_hash"
        whenever(context.getString(R.string.wallet__payment_retries_exhausted)).thenReturn("No route worked")
        payWithLookUp(bolt11, paymentHash) { awaitCancellation() }

        sut.sendEffect.test {
            sut.setSendEvent(SendEvent.PayConfirmed)
            runCurrent()
            emitNodeEvent(Event.PaymentFailed(paymentHash, paymentHash, PaymentFailureReason.RETRIES_EXHAUSTED))
            runCurrent()

            assertEquals("No route worked", assertIs<SendEffect.NavigateToError>(awaitItem()).failure.message)
        }
        verify(pendingPaymentRepo, never()).track(paymentHash)
    }

    @Test
    fun `an earlier attempt's failure opens no error over the retry of its invoice`() = test {
        val effects = mutableListOf<SendEffect>()
        val collected = launch { sut.sendEffect.collect { effects += it } }
        for ((hash, isPaidFirst) in mapOf("01" to false, "02" to true)) {
            val refreshed = CompletableDeferred<Unit>()
            val lookUp = failAndPayAgain(hash, refreshed)
            effects.clear()

            if (!isPaidFirst) refreshed.complete(Unit)
            runCurrent()
            assertEquals(emptyList(), effects, "Paid first: $isPaidFirst")
            lookUp.complete(succeeded(hash))
            runCurrent()
            refreshed.complete(Unit)
            runCurrent()

            assertEquals(listOf<SendEffect>(SendEffect.PaymentSuccess), effects, "Paid first: $isPaidFirst")
            sut.hideSheet()
            advanceUntilIdle()
        }
        collected.cancel()
    }

    @Test
    fun `an earlier attempt's failure that comes while Send waits for the retry leaves it open`() = test {
        val pending = usePendingPayments()
        val effects = mutableListOf<SendEffect>()
        val collected = launch { sut.sendEffect.collect { effects += it } }
        for ((hash, isPaid) in mapOf("01" to true, "02" to false)) {
            whenever { lightningRepo.canStillPay(hash) }.thenReturn(true)
            payInOpenSend(hash) { null }
            effects.clear()

            emitNodeEvent(failed(hash))
            runCurrent()
            assertEquals(emptyList(), effects, "Paid: $isPaid")
            if (isPaid) emitNodeEvent(succeeded(hash))
            advanceUntilIdle()

            assertEquals(isPaid, effects.single() == SendEffect.PaymentSuccess)
            assertEquals(!isPaid, effects.single() is SendEffect.NavigateToPending)
            assertEquals(!isPaid, pending.isPending(hash))
            sut.hideSheet()
            advanceUntilIdle()
        }
        collected.cancel()
    }

    @Test
    fun `a failure that Send showed shows nothing more when its event is handled late`() = test {
        val told = stubPaymentMessages()
        val effects = mutableListOf<SendEffect>()
        val collected = launch { sut.sendEffect.collect { effects += it } }
        for ((hash, isPaidAgain) in mapOf("01" to false, "02" to true)) {
            val handled = CompletableDeferred<Unit>()
            whenever { quickPayRepo.signalCompletion(anyOrNull(), anyOrNull(), any(), anyOrNull(), anyOrNull()) }
                .doSuspendableAnswer {
                    if (!it.getArgument<Boolean>(2)) handled.await()
                    QuickPayCompletionOutcome.None
                }
            payInOpenSend(hash) { null }
            effects.clear()
            emitNodeEvent(failed(hash))
            runCurrent()
            assertIs<SendEffect.NavigateToError>(effects.single(), "Paid again: $isPaidAgain")
            if (isPaidAgain) {
                confirmCurrentPayment(settle = { advanceTimeBy(1.seconds) })
                emitNodeEvent(succeeded(hash))
                runCurrent()
                assertEquals(SendEffect.PaymentSuccess, effects.last())
            }
            effects.clear()

            handled.complete(Unit)
            advanceUntilIdle()

            assertEquals(emptyList(), effects, "Paid again: $isPaidAgain")
            sut.hideSheet()
            advanceUntilIdle()
        }
        assertEquals(emptyList(), told)
        collected.cancel()
    }

    @Test
    fun `the failure of a payment left pending doesn't end the retry that started meanwhile`() = test {
        val pending = usePendingPayments()
        val effects = mutableListOf<SendEffect>()
        val collected = launch { sut.sendEffect.collect { effects += it } }
        val refreshed = CompletableDeferred<Unit>()
        whenever { activityRepo.handlePaymentEvent("01") }.doSuspendableAnswer { refreshed.await() }
        payInOpenSend("01") { null }
        advanceUntilIdle()
        assertTrue(pending.isPending("01"))

        // Send stopped waiting for the first one, and its failure is still handled when the second one goes out.
        emitNodeEvent(failed("01"))
        runCurrent()
        payInOpenSend("01") { null }
        effects.clear()
        refreshed.complete(Unit)
        runCurrent()

        assertTrue(pending.isPending("01"))
        assertEquals(emptyList(), effects)
        emitNodeEvent(succeeded("01"))
        advanceUntilIdle()
        assertFalse(pending.isPending("01"))
        assertTrue(SendEffect.PaymentSuccess in effects)
        collected.cancel()
    }

    @Test
    fun `a failure that the node couldn't confirm ends the payment after a sync once it can`() = test {
        val pending = usePendingPayments()
        val told = toldByToasts()
        val resolutions = mutableListOf<PendingPaymentResolution>()
        val collected = launch { pending.resolution.collect { resolutions += it } }
        for ((hash, isOpen) in mapOf("01" to true, "02" to false)) {
            var found: Event? = null
            val sent = CompletableDeferred<Unit>()
            whenever { lightningRepo.canStillPay(hash) }.thenAnswer { found == null }
            payInOpenSend(hash, sent) { found }
            emitNodeEvent(Event.PaymentFailed(hash, hash, PaymentFailureReason.RETRIES_EXHAUSTED))
            sent.complete(Unit)
            advanceUntilIdle()
            pending.setActiveHash(hash.takeIf { isOpen })
            if (!isOpen) sut.hideSheet()
            advanceUntilIdle()
            told.clear()
            resolutions.clear()

            emitNodeEvent(Event.SyncCompleted(SyncType.LIGHTNING_WALLET, 100u))
            advanceUntilIdle()
            assertTrue(pending.isPending(hash), "The node still can't say")
            found = failed(hash)
            emitNodeEvent(Event.SyncCompleted(SyncType.LIGHTNING_WALLET, 101u))
            advanceUntilIdle()

            val failure = PendingPaymentResolution.Failure(hash, PaymentFailureReason.RETRIES_EXHAUSTED)
            assertEquals(listOf<PendingPaymentResolution>(failure), resolutions, "Open: $isOpen")
            assertEquals(if (isOpen) emptyList() else listOf("PendingPaymentFailedToast"), told, "Open: $isOpen")
            sut.hideSheet()
            advanceUntilIdle()
        }
        collected.cancel()
    }

    @Test
    fun `a pending payment stays pending over a failure that the node can't confirm`() = test {
        val pending = usePendingPayments()
        val told = toldByToasts()
        val resolutions = mutableListOf<PendingPaymentResolution>()
        val collected = launch { pending.resolution.collect { resolutions += it } }
        for ((hash, isOfSend) in mapOf("01" to true, "02" to false)) {
            var found: Event? = null
            if (isOfSend) {
                payInOpenSend(hash) { found }
                advanceUntilIdle()
                pending.setActiveHash(hash)
            } else {
                whenever { lightningRepo.settledSparkSendEvent(eq(hash), any()) }.doSuspendableAnswer { found }
                pending.track(hash)
            }
            told.clear()
            resolutions.clear()

            whenever { lightningRepo.canStillPay(hash) }.thenReturn(true)
            emitNodeEvent(Event.PaymentFailed(hash, hash, PaymentFailureReason.RETRIES_EXHAUSTED))
            advanceUntilIdle()
            assertTrue(pending.isPending(hash), "Of Send: $isOfSend")
            assertEquals(emptyList(), told, "Of Send: $isOfSend")

            found = failed(hash)
            emitNodeEvent(Event.SyncCompleted(SyncType.LIGHTNING_WALLET, 100u))
            advanceUntilIdle()

            val failure = PendingPaymentResolution.Failure(hash, PaymentFailureReason.RETRIES_EXHAUSTED)
            assertEquals(listOf<PendingPaymentResolution>(failure), resolutions, "Of Send: $isOfSend")
            assertEquals(if (isOfSend) emptyList() else listOf("PendingPaymentFailedToast"), told)
            sut.hideSheet()
            advanceUntilIdle()
        }
        collected.cancel()
    }

    @Test
    fun `a payment shown as sent stays so over a failure that the node can't confirm`() = test {
        val told = stubPaymentMessages()
        val effects = mutableListOf<SendEffect>()
        val collected = launch { sut.sendEffect.collect { effects += it } }
        payInOpenSend("01") { null }
        emitNodeEvent(succeeded("01"))
        advanceUntilIdle()
        assertTrue(SendEffect.PaymentSuccess in effects)
        effects.clear()

        whenever { lightningRepo.canStillPay("01") }.thenReturn(true)
        emitNodeEvent(failed("01"))
        advanceUntilIdle()

        assertEquals(emptyList(), effects)
        assertEquals(emptyList(), told)
        collected.cancel()
    }

    @Test
    fun `a failure that Spark couldn't confirm ends the payment once Spark is connected again`() = test {
        val pending = usePendingPayments()
        var found: Event? = null
        val sent = CompletableDeferred<Unit>()
        whenever { lightningRepo.canStillPay("01") }.thenAnswer { found == null }
        payInOpenSend("01", sent) { found }
        emitNodeEvent(failed("01"))
        sent.complete(Unit)
        advanceUntilIdle()
        assertTrue(pending.isPending("01"))

        found = failed("01")
        isSparkReady.value = true
        advanceUntilIdle()

        assertFalse(pending.isPending("01"))
    }

    @Test
    fun `the failure of a retry whose Send closed is told once, whatever an earlier attempt's event does`() = test {
        val told = stubPaymentMessages()
        val refreshed = CompletableDeferred<Unit>()
        val lookUp = failAndPayAgain("01", refreshed)
        sut.hideSheet()
        refreshed.complete(Unit)
        runCurrent()
        assertEquals(emptyList(), told)

        lookUp.complete(null)
        emitNodeEvent(failed("01"))
        advanceUntilIdle()

        assertEquals(listOf("PaymentFailedToast"), told)
    }

    /**
     * Fails a payment of [hash] and pays its invoice again, while the event of the failure still waits until the
     * activity is [refreshed]. Returns what the retry's look-up waits for.
     */
    private suspend fun TestScope.failAndPayAgain(
        hash: String,
        refreshed: CompletableDeferred<Unit>,
    ): CompletableDeferred<Event?> {
        val lookUp = CompletableDeferred<Event?>()
        whenever { activityRepo.handlePaymentEvent(hash) }.doSuspendableAnswer { refreshed.await() }
        payInOpenSend(hash) { null }
        emitNodeEvent(failed(hash))
        runCurrent()
        whenever { lightningRepo.settledSparkSendEvent(eq(hash), any()) }.doSuspendableAnswer { lookUp.await() }
        confirmCurrentPayment(settle = { advanceTimeBy(1.seconds) })
        verify(lightningRepo, times(2)).payInvoice(eq("$TEST_SEND_BOLT11$hash"), anyOrNull(), anyOrNull(), any())
        return lookUp
    }

    @Test
    fun `a failure that comes while an open Send looks its payment up is told by Send alone`() = test {
        val told = stubPaymentMessages()
        val effects = mutableListOf<SendEffect>()
        val collected = launch { sut.sendEffect.collect { effects += it } }
        for (isPaid in listOf(true, false)) {
            val hash = if (isPaid) "01" else "02"
            val canStillPay = CompletableDeferred<Boolean>()
            whenever { lightningRepo.canStillPay(hash) }.doSuspendableAnswer { canStillPay.await() }
            payInOpenSend(hash) { if (canStillPay.await()) succeeded(hash) else awaitCancellation() }
            effects.clear()

            emitNodeEvent(failed(hash))
            runCurrent()
            assertEquals(emptyList(), effects, "Paid: $isPaid")

            canStillPay.complete(isPaid)
            runCurrent()
            val shown = effects.single()
            if (isPaid) assertEquals(SendEffect.PaymentSuccess, shown) else assertIs<SendEffect.NavigateToError>(shown)
            sut.hideSheet()
            advanceUntilIdle()
        }
        assertEquals(emptyList(), told)
        collected.cancel()
    }

    @Test
    fun `a failure that comes before Send waits for its payment is shown without the time limit`() = test {
        val effects = mutableListOf<SendEffect>()
        val collected = launch { sut.sendEffect.collect { effects += it } }
        val sent = CompletableDeferred<Unit>()
        whenever(context.getString(R.string.wallet__payment_retries_exhausted)).thenReturn("No route worked")
        // What the look-up finds has no reason, only the event does.
        payInOpenSend("01", sent) { includesFailure -> failed("01").takeIf { includesFailure } }
        effects.clear()

        emitNodeEvent(Event.PaymentFailed("01", "01", PaymentFailureReason.RETRIES_EXHAUSTED))
        runCurrent()
        assertEquals(emptyList(), effects)

        sent.complete(Unit)
        runCurrent()
        assertEquals("No route worked", assertIs<SendEffect.NavigateToError>(effects.single()).failure.message)
        collected.cancel()
    }

    @Test
    fun `a failure that Send's watch missed is shown without the time limit, whenever it is handled`() = test {
        val effects = mutableListOf<SendEffect>()
        val collected = launch { sut.sendEffect.collect { effects += it } }
        whenever(context.getString(R.string.wallet__payment_retries_exhausted)).thenReturn("No route worked")
        whenever(lightningRepo.nodeEventUpdates).thenReturn(MutableSharedFlow())
        for ((hash, isOfSpark) in mapOf("01" to false, "02" to true)) {
            // An earlier attempt's, had the other of the two told it.
            whenever { lightningRepo.canStillPay(hash, isOfSpark = !isOfSpark) }.thenReturn(true)
            for (isHandledFirst in listOf(true, false)) {
                val name = "Of Spark: $isOfSpark, handled first: $isHandledFirst"
                val sent = CompletableDeferred<Unit>()
                payInOpenSend(hash, sent) { null }
                effects.clear()

                if (!isHandledFirst) sent.complete(Unit)
                runCurrent()
                val failure = Event.PaymentFailed(hash, hash, PaymentFailureReason.RETRIES_EXHAUSTED)
                emitNodeEvent(failure, isOfSpark = isOfSpark)
                sent.complete(Unit)
                runCurrent()

                val shown = assertIs<SendEffect.NavigateToError>(effects.singleOrNull(), name)
                assertEquals("No route worked", shown.failure.message, name)
                sut.hideSheet()
                advanceUntilIdle()
            }
        }
        collected.cancel()
    }

    @Test
    fun `an earlier attempt's failure that Send's watch missed opens no error, and the retry's own does`() = test {
        val effects = mutableListOf<SendEffect>()
        val collected = launch { sut.sendEffect.collect { effects += it } }
        val sent = CompletableDeferred<Unit>()
        whenever(context.getString(R.string.wallet__payment_retries_exhausted)).thenReturn("No route worked")
        whenever(lightningRepo.nodeEventUpdates).thenReturn(MutableSharedFlow())
        whenever { lightningRepo.canStillPay("01", isOfSpark = false) }.thenReturn(true)
        payInOpenSend("01", sent) { null }
        effects.clear()

        emitNodeEvent(failed("01"))
        sent.complete(Unit)
        runCurrent()
        assertEquals(emptyList(), effects)

        whenever { lightningRepo.canStillPay("01", isOfSpark = false) }.thenReturn(false)
        emitNodeEvent(Event.PaymentFailed("01", "01", PaymentFailureReason.RETRIES_EXHAUSTED))
        runCurrent()
        assertEquals("No route worked", assertIs<SendEffect.NavigateToError>(effects.single()).failure.message)
        collected.cancel()
    }

    @Test
    fun `a node failure read once Spark pays the retry opens no error, and Spark's own does`() = test {
        val effects = mutableListOf<SendEffect>()
        val collected = launch { sut.sendEffect.collect { effects += it } }
        whenever { lightningRepo.canStillPay("01", isOfSpark = false) }.thenReturn(true)
        payInOpenSend("01") { null }
        effects.clear()

        emitNodeEvent(failed("01"))
        runCurrent()
        assertEquals(emptyList(), effects)

        emitNodeEvent(failed("01"), isOfSpark = true)
        runCurrent()
        assertIs<SendEffect.NavigateToError>(effects.single())
        collected.cancel()
    }

    @Test
    fun `an earlier attempt's failure ends no QuickPay and is told nowhere`() = test {
        val pending = usePendingPayments()
        val told = toldByToasts()
        pending.track("01")
        for (hash in listOf("01", "02")) {
            whenever { lightningRepo.isOfEarlierAttempt(failed(hash), isOfSpark = false) }.thenReturn(true)

            emitNodeEvent(failed(hash))
            advanceUntilIdle()
        }

        verify(quickPayRepo, never()).signalCompletion(anyOrNull(), anyOrNull(), any(), anyOrNull(), anyOrNull())
        assertTrue(pending.isPending("01"))
        assertEquals(emptyList(), told)
    }

    @Test
    fun `a payment that is tried again while an earlier failure is handled isn't told as failed`() = test {
        val told = stubPaymentMessages()
        // Neither Send nor the QuickPay on screen made the first one, as when its QuickPay was closed.
        var isTriedAgain = false
        whenever { activityRepo.handlePaymentEvent("01") }.doSuspendableAnswer { isTriedAgain = true }
        whenever { lightningRepo.isOfEarlierAttempt(failed("01"), isOfSpark = false) }.thenAnswer { isTriedAgain }
        whenever { lightningRepo.canStillPay("01", isOfSpark = false) }.thenAnswer { isTriedAgain }

        emitNodeEvent(failed("01"))
        advanceUntilIdle()

        assertTrue(isTriedAgain)
        assertEquals(emptyList(), told)
    }

    @Test
    fun `the retry's failure is told once after an earlier attempt's was skipped while its Send waited`() = test {
        val told = stubPaymentMessages()
        val lookUp = CompletableDeferred<Event?>()
        whenever { lightningRepo.isOfEarlierAttempt(failed("01"), isOfSpark = false) }.thenReturn(true)
        whenever { lightningRepo.canStillPay("01") }.thenReturn(true)
        payInOpenSend("01") { lookUp.await() }
        emitNodeEvent(failed("01"))
        runCurrent()
        sut.hideSheet()
        whenever { lightningRepo.isOfEarlierAttempt(failed("01"), isOfSpark = false) }.thenReturn(false)
        whenever { lightningRepo.canStillPay("01") }.thenReturn(false)

        // The closed Send finds the retry's failure before its event comes.
        lookUp.complete(failed("01"))
        runCurrent()
        emitNodeEvent(failed("01"))
        advanceUntilIdle()

        assertEquals(listOf("PaymentFailedToast"), told)
    }

    @Test
    fun `a failure left to a Send that closed meanwhile is told once by a message`() = test {
        val told = stubPaymentMessages()
        val canStillPay = CompletableDeferred<Boolean>()
        whenever { lightningRepo.canStillPay("01") }.doSuspendableAnswer { canStillPay.await() }
        payInOpenSend("01") { awaitCancellation() }
        emitNodeEvent(failed("01"))
        runCurrent()

        sut.hideSheet()
        canStillPay.complete(false)
        advanceUntilIdle()

        assertEquals(listOf("PaymentFailedToast"), told)
    }

    @Test
    fun `an earlier attempt noted as pending ends with the failure of the retry`() = test {
        val pending = usePendingPayments()
        val told = toldByToasts()
        payInOpenSend("01") { includesFailure -> if (includesFailure) failed("01") else awaitCancellation() }
        pending.track("01")

        emitNodeEvent(failed("01"))
        runCurrent()

        assertFalse(pending.isPending("01"))
        assertEquals(emptyList(), told)
    }

    @Test
    fun `an earlier attempt noted as pending ends after a sync once the retry's failure is listed`() = test {
        val pending = usePendingPayments()
        val resolutions = mutableListOf<PendingPaymentResolution>()
        val collected = launch { pending.resolution.collect { resolutions += it } }
        for ((hash, isFailureKept) in mapOf("01" to false, "02" to true)) {
            resolutions.clear()
            pending.track(hash)
            if (isFailureKept) {
                whenever { lightningRepo.canStillPay(hash) }.thenReturn(true)
                emitNodeEvent(Event.PaymentFailed(hash, hash, PaymentFailureReason.ROUTE_NOT_FOUND))
                advanceUntilIdle()
                whenever { lightningRepo.canStillPay(hash) }.thenReturn(false)
            }
            var isListed = false
            payInOpenSend(hash) { includesFailure ->
                if (includesFailure) failed(hash).takeIf { isListed } else awaitCancellation()
            }
            emitNodeEvent(Event.PaymentFailed(hash, hash, PaymentFailureReason.RETRIES_EXHAUSTED))
            runCurrent()
            assertTrue(pending.isPending(hash), "Kept: $isFailureKept")

            isListed = true
            emitNodeEvent(Event.SyncCompleted(SyncType.LIGHTNING_WALLET, 100u))
            advanceUntilIdle()

            val failure = PendingPaymentResolution.Failure(hash, PaymentFailureReason.RETRIES_EXHAUSTED)
            assertEquals(listOf<PendingPaymentResolution>(failure), resolutions, "Kept: $isFailureKept")
            sut.hideSheet()
            advanceUntilIdle()
        }
        collected.cancel()
    }

    /** Pays the invoice of [hash] in an open Send, which waits until it is [sent] and then for what [lookUp] says. */
    private suspend fun TestScope.payInOpenSend(
        hash: String,
        sent: CompletableDeferred<Unit>? = null,
        lookUp: suspend (includesFailure: Boolean) -> Event?,
    ) {
        balanceState.value = BalanceState(maxSendLightningSats = 100_000u)
        whenever { lightningRepo.payInvoice(any(), anyOrNull(), anyOrNull(), any()) }.doSuspendableAnswer {
            sent?.await()
            Result.success(hash)
        }
        whenever { lightningRepo.settledSparkSendEvent(eq(hash), any()) }
            .doSuspendableAnswer { lookUp(it.getArgument(1)) }
        openLightningSend(TestSend(isLink = false), hash = hash, sats = 1_000u)
        confirmCurrentPayment(settle = { advanceTimeBy(1.seconds) })
    }

    private suspend fun payWithLookUp(bolt11: String, paymentHash: String, lookUp: suspend () -> Event?) {
        balanceState.value = BalanceState(maxSendLightningSats = 100_000u)
        whenever(lightningRepo.payInvoice(bolt11 = bolt11, sats = null)).thenReturn(Result.success(paymentHash))
        whenever(lightningRepo.settledSparkSendEvent(eq(paymentHash), any())).doSuspendableAnswer { lookUp() }
        setSendState(
            SendUiState(
                address = bolt11,
                amount = 1000u,
                payMethod = SendMethod.LIGHTNING,
                decodedInvoice = lightningInvoice(bolt11, amountSats = 1000u),
            ),
        )
    }

    private fun paymentSuccessful(paymentHash: String) = Event.PaymentSuccessful(
        paymentId = paymentHash,
        paymentHash = paymentHash,
        paymentPreimage = "preimage",
        feePaidMsat = 0uL,
    )

    @Test
    fun `pending spark send whose success was handled before it was tracked resolves as sent`() = test {
        val bolt11 = "lnbcrt1sparkpending"
        val paymentHash = "spark_hash"
        balanceState.value = BalanceState(maxSendLightningSats = 100_000u)
        whenever(lightningRepo.payInvoice(bolt11 = bolt11, sats = null))
            .thenReturn(Result.failure(PaymentPendingException(paymentHash)))
        // Spark's success was handled after the send returned pending, before the send screen tracked it.
        whenever(lightningRepo.settledSparkSendEvent(eq(paymentHash), any())).thenReturn(
            Event.PaymentSuccessful(
                paymentId = paymentHash,
                paymentHash = paymentHash,
                paymentPreimage = "preimage",
                feePaidMsat = 0uL,
            ),
        )
        whenever(pendingPaymentRepo.isPending(paymentHash)).thenReturn(true)
        setSendState(
            SendUiState(
                address = bolt11,
                amount = 1000u,
                payMethod = SendMethod.LIGHTNING,
                decodedInvoice = lightningInvoice(bolt11, amountSats = 1000u),
            ),
        )

        sut.setSendEvent(SendEvent.PayConfirmed)
        advanceUntilIdle()

        verify(pendingPaymentRepo).track(paymentHash)
        verify(pendingPaymentRepo).resolve(PendingPaymentResolution.Success(paymentHash))
    }

    @Test
    fun `LNURL pay comment is saved and applied as the activity note`() = test {
        val paymentHash = "010203"
        val bolt11 = "lnbcrt1lnurlcomment"
        stubLnurlPayment(bolt11 = bolt11, description = null, payResult = Result.success(paymentHash))

        sut.setSendEvent(SendEvent.PayConfirmed)
        advanceUntilIdle()
        emitNodeEvent(
            Event.PaymentSuccessful(
                paymentId = "payment_id",
                paymentHash = paymentHash,
                paymentPreimage = "preimage",
                feePaidMsat = 10uL,
            ),
        )
        advanceUntilIdle()

        inOrder(activityRepo, lightningRepo) {
            verify(activityRepo).savePendingLightningMessage(paymentHash, "thanks")
            verify(lightningRepo).payInvoice(bolt11 = bolt11, sats = 1_000uL)
            verify(activityRepo).setLightningMessageIfEmpty(paymentHash, "thanks")
        }
        verify(activityRepo, never()).clearPendingLightningMessage(any())
    }

    @Test
    fun `LNURL pay comment is applied when the payment is pending`() = test {
        val paymentHash = "010203"
        val bolt11 = "lnbcrt1lnurlpending"
        stubLnurlPayment(
            bolt11 = bolt11,
            description = null,
            payResult = Result.failure(PaymentPendingException(paymentHash)),
        )

        sut.setSendEvent(SendEvent.PayConfirmed)
        advanceUntilIdle()

        verify(activityRepo).savePendingLightningMessage(paymentHash, "thanks")
        verify(activityRepo).setLightningMessageIfEmpty(paymentHash, "thanks")
        verify(activityRepo, never()).clearPendingLightningMessage(any())
    }

    @Test
    fun `LNURL pay comment does not replace the invoice description`() = test {
        val paymentHash = "010203"
        val bolt11 = "lnbcrt1lnurldescription"
        stubLnurlPayment(bolt11 = bolt11, description = "Invoice description", payResult = Result.success(paymentHash))

        sut.setSendEvent(SendEvent.PayConfirmed)
        advanceUntilIdle()
        emitNodeEvent(
            Event.PaymentSuccessful(
                paymentId = "payment_id",
                paymentHash = paymentHash,
                paymentPreimage = "preimage",
                feePaidMsat = 10uL,
            ),
        )
        advanceUntilIdle()

        verify(lightningRepo).payInvoice(bolt11 = bolt11, sats = 1_000uL)
        verify(activityRepo, never()).savePendingLightningMessage(any(), any())
        verify(activityRepo, never()).setLightningMessageIfEmpty(any(), any())
    }

    @Test
    fun `failed LNURL payment clears the pending comment`() = test {
        val paymentHash = "010203"
        val bolt11 = "lnbcrt1lnurlfailed"
        stubLnurlPayment(bolt11 = bolt11, description = null, payResult = Result.failure(AppError("boom")))

        sut.setSendEvent(SendEvent.PayConfirmed)
        advanceUntilIdle()

        verify(activityRepo).savePendingLightningMessage(paymentHash, "thanks")
        verify(activityRepo).clearPendingLightningMessage(paymentHash)
        verify(activityRepo, never()).setLightningMessageIfEmpty(any(), any())
    }

    @Test
    fun `amount change clears confirmedWarnings`() = test {
        sut.setIsAuthenticated(true)
        setUnifiedState(amount = 1000u)
        sut.setSendEvent(SendEvent.ConfirmAmountWarning(SanityWarning.VALUE_OVER_100_USD))
        advanceUntilIdle()

        assertTrue(sut.sendUiState.value.confirmedWarnings.isNotEmpty())

        sut.setSendEvent(SendEvent.AmountChange(2000u))
        advanceUntilIdle()

        assertTrue(sut.sendUiState.value.confirmedWarnings.isEmpty())
    }

    @Test
    fun `refreshing onchain fees preserves lightning fee`() = test {
        setUnifiedState(amount = 1000u, payMethod = SendMethod.LIGHTNING, lightningFeeSats = 42)
        advanceUntilIdle()

        sut.setSendEvent(SendEvent.SpeedAndFee)
        advanceUntilIdle()

        assertEquals(42, sut.sendUiState.value.lightningFeeSats)
    }

    @Test
    fun `selecting speed pops before hardware max spendable finishes`() = test {
        val maxStarted = CompletableDeferred<Unit>()
        val finishMax = CompletableDeferred<Unit>()
        whenever { hwWalletRepo.maxSpendableFunding(any(), any(), any()) }
            .doSuspendableAnswer {
                maxStarted.complete(Unit)
                finishMax.await()
                Result.success(48_000uL)
            }
        val previousFeeUi = OnchainFeeUi(
            rate = FeeRate.NORMAL,
            sats = 141,
            estimates = persistentMapOf(FeeRate.NORMAL to 141L),
        )
        setSendState(
            SendUiState(
                address = REGTEST_ADDRESS,
                amount = 1_000u,
                payMethod = SendMethod.ONCHAIN,
                speed = TransactionSpeed.Medium,
                hardwareWalletId = HARDWARE_WALLET_ID,
                hardwareWalletName = "Trezor",
                hardwareAvailableSats = 50_000uL,
                feeRates = FeeRates(fast = 5u, mid = 3u, slow = 1u),
                onchainFeeUi = previousFeeUi,
            )
        )

        sut.sendEffect.test {
            sut.setTransactionSpeed(TransactionSpeed.Fast)
            assertEquals(SendEffect.PopBack(SendRoute.Confirm), awaitItem())
            assertEquals(TransactionSpeed.Fast, sut.sendUiState.value.speed)
            assertEquals(previousFeeUi.copy(isLoading = true), sut.sendUiState.value.onchainFeeUi)
            maxStarted.await()
            finishMax.complete(Unit)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `changing speed resets selected utxos from previous rate`() = test {
        whenever { lightningRepo.calculateTotalFee(any(), anyOrNull(), any(), anyOrNull(), anyOrNull(), any()) }
            .thenReturn(Result.success(200uL))
        whenever { lightningRepo.determineUtxosToSpend(any(), any()) }
            .thenReturn(null)
        val selectedUtxos = persistentListOf(mock<SpendableUtxo>())
        setSendState(
            SendUiState(
                address = REGTEST_ADDRESS,
                amount = 1_000u,
                payMethod = SendMethod.ONCHAIN,
                speed = TransactionSpeed.Medium,
                feeRates = FeeRates(fast = 5u, mid = 3u, slow = 1u),
                selectedUtxos = selectedUtxos,
                onchainFeeUi = OnchainFeeUi(
                    rate = FeeRate.NORMAL,
                    sats = 141,
                    estimates = persistentMapOf(FeeRate.NORMAL to 141L),
                ),
            )
        )

        sut.setTransactionSpeed(TransactionSpeed.Fast)
        advanceUntilIdle()

        assertNull(sut.sendUiState.value.selectedUtxos)
    }

    @Test
    fun `changing speed keeps previous onchain fee while estimates refresh`() = test {
        val feeEstimateStarted = CompletableDeferred<Unit>()
        val finishFeeEstimate = CompletableDeferred<Unit>()
        whenever { lightningRepo.calculateTotalFee(any(), anyOrNull(), any(), anyOrNull(), anyOrNull(), any()) }
            .doSuspendableAnswer {
                feeEstimateStarted.complete(Unit)
                finishFeeEstimate.await()
                Result.success(200uL)
            }
        val previousFeeUi = OnchainFeeUi(
            rate = FeeRate.FAST,
            sats = 100,
            estimates = persistentMapOf(FeeRate.FAST to 100L),
        )
        setSendState(
            SendUiState(
                address = REGTEST_ADDRESS,
                amount = 1_000u,
                payMethod = SendMethod.ONCHAIN,
                speed = TransactionSpeed.Fast,
                feeRates = FeeRates(fast = 5u, mid = 3u, slow = 1u),
                onchainFeeUi = previousFeeUi,
            )
        )

        sut.setTransactionSpeed(TransactionSpeed.Slow)
        feeEstimateStarted.await()

        assertEquals(TransactionSpeed.Slow, sut.sendUiState.value.speed)
        assertEquals(previousFeeUi.copy(isLoading = true), sut.sendUiState.value.onchainFeeUi)

        finishFeeEstimate.complete(Unit)
        advanceUntilIdle()

        assertEquals(FeeRate.SLOW, sut.sendUiState.value.onchainFeeUi.rate)
        assertEquals(200, sut.sendUiState.value.onchainFeeUi.sats)
        assertFalse(sut.sendUiState.value.onchainFeeUi.isLoading)
    }

    @Test
    fun `lastLightningFee persists after switching to onchain`() = test {
        balanceState.value = BalanceState(
            maxSendOnchainSats = 100_000u,
            maxSendLightningSats = 100_000u,
        )
        setUnifiedState(
            amount = 1000u,
            payMethod = SendMethod.LIGHTNING,
            lightningFeeSats = 42,
            lastLightningFee = 42L,
        )
        advanceUntilIdle()

        sut.setTransactionSpeed(TransactionSpeed.Medium)
        advanceUntilIdle()

        assertEquals(SendMethod.ONCHAIN, sut.sendUiState.value.payMethod)
        assertEquals(42L, sut.sendUiState.value.lastLightningFee)
    }

    @Test
    fun `lastLightningFee is zero initially`() = test {
        assertEquals(0L, sut.sendUiState.value.lastLightningFee)
    }

    private fun swipeToPay() = sut.setSendEvent(SendEvent.SwipeToPay(sut.sendUiState.value.session))

    /** Pays what Send shows. With less than all the time to [settle], the payment still waits for how it ends. */
    private suspend fun TestScope.confirmCurrentPayment(settle: () -> Unit = { advanceUntilIdle() }) {
        swipeToPay()
        settle()
        acceptWarnings()
        assertTrue(sut.sendUiState.value.shouldConfirmPay, "The swipe asked for no confirmation")
        sut.setSendEvent(SendEvent.PayConfirmed)
        settle()
    }

    private fun TestScope.acceptWarnings() {
        while (true) {
            val warning = sut.sendUiState.value.showSanityWarningDialog ?: return
            sut.setIsAuthenticated(true)
            sut.setSendEvent(SendEvent.ConfirmAmountWarning(warning))
            advanceUntilIdle()
        }
    }

    /**
     * Stands in for the repository's prepared send: a mining fee above the approved one is handed to the reviewer,
     * and only its return lets the same prepared transaction be broadcast.
     */
    private fun TestScope.settlePreparedPayment() {
        // Short of the review's own timeout, which advanceUntilIdle would run into.
        advanceTimeBy(5.seconds)
        runCurrent()
    }

    private fun TestScope.confirmPreparedPayment() {
        swipeToPay()
        settlePreparedPayment()
        sut.setSendEvent(SendEvent.PayConfirmed)
        settlePreparedPayment()
    }

    private fun verifyFeeChangedNotSentToast() {
        verify(toastManager).enqueue(
            check {
                assertEquals(Toast.ToastType.WARNING, it.type)
                assertEquals("Fees changed", it.title)
                assertEquals("Fee changed, payment not sent", it.description)
            },
        )
    }

    private suspend fun stubPreparedOnchainSend(
        preparedFeeSats: ULong,
        beforeReview: () -> Unit = {},
        onBroadcast: () -> Unit,
    ) {
        whenever {
            lightningRepo.sendOnChain(
                address = any(),
                sats = any(),
                speed = anyOrNull(),
                utxosToSpend = anyOrNull(),
                feeRates = anyOrNull(),
                isTransfer = any(),
                channelId = anyOrNull(),
                isMaxAmount = any(),
                tags = any(),
                beforeSendAttempt = any(),
                onBroadcast = any(),
                requestId = anyOrNull(),
                orderId = anyOrNull(),
                transferContext = anyOrNull(),
                payerIdentity = anyOrNull(),
                paymentDeadlineAt = anyOrNull(),
                contactPublicKey = anyOrNull(),
                approvedMiningFeeSats = anyOrNull(),
                reviewHigherFee = anyOrNull(),
                recheckBeforeSubmission = any(),
                onPrepared = any(),
                paykitAttemptId = anyOrNull(),
            )
        }.doSuspendableAnswer { invocation ->
            runSuspendCatching {
                invocation.getArgument<suspend () -> Unit>(9)()
                val approvedFeeSats = requireNotNull(invocation.getArgument<ULong?>(17))
                if (preparedFeeSats > approvedFeeSats) {
                    val receipt = OnchainPreparedReceipt(
                        txid = "txid",
                        inputs = listOf(OnchainSendInput("11".repeat(32), 0u)),
                        address = invocation.getArgument(0),
                        amountSats = invocation.getArgument<Long>(1).toULong(),
                        feeRateSatsPerVByte = 1uL,
                        miningFeeSats = preparedFeeSats,
                    )
                    val review = requireNotNull(invocation.getArgument<(suspend (OnchainPreparedReceipt) -> Unit)?>(18))
                    beforeReview()
                    runSuspendCatching { review(receipt) }.getOrElse { throw OnchainSendNotDispatchedError(it) }
                }
                onBroadcast()
                OnchainSendOutcome.Accepted("txid")
            }
        }
    }

    private suspend fun verifyOnchainSendCount(count: Int) {
        verify(lightningRepo, times(count)).sendOnChain(
            address = any(),
            sats = any(),
            speed = anyOrNull(),
            utxosToSpend = anyOrNull(),
            feeRates = anyOrNull(),
            isTransfer = any(),
            channelId = anyOrNull(),
            isMaxAmount = any(),
            tags = any(),
            beforeSendAttempt = any(),
            onBroadcast = any(),
            requestId = anyOrNull(),
            orderId = anyOrNull(),
            transferContext = anyOrNull(),
            payerIdentity = anyOrNull(),
            paymentDeadlineAt = anyOrNull(),
            contactPublicKey = anyOrNull(),
            approvedMiningFeeSats = anyOrNull(),
            reviewHigherFee = anyOrNull(),
            recheckBeforeSubmission = any(),
            onPrepared = any(),
            paykitAttemptId = anyOrNull(),
        )
    }

    private suspend fun stubSuccessfulOnchainSend(address: String, sats: ULong, txId: String = "txid") {
        stubOnchainSend(address, sats, Result.success(OnchainSendOutcome.Accepted(txId)), broadcastTxId = txId)
    }

    private suspend fun verifyOnchainSend(
        address: String,
        sats: ULong,
        speed: TransactionSpeed,
        feeRates: FeeRates,
        isMaxAmount: Boolean,
    ) {
        verify(lightningRepo).sendOnChain(
            address = eq(address),
            sats = eq(sats),
            speed = eq(speed),
            utxosToSpend = isNull(),
            feeRates = eq(feeRates),
            isTransfer = any(),
            channelId = anyOrNull(),
            isMaxAmount = eq(isMaxAmount),
            tags = any(),
            beforeSendAttempt = any(),
            onBroadcast = any(),
            requestId = anyOrNull(),
            orderId = anyOrNull(),
            transferContext = anyOrNull(),
            payerIdentity = anyOrNull(),
            paymentDeadlineAt = anyOrNull(),
            contactPublicKey = anyOrNull(),
            approvedMiningFeeSats = anyOrNull(),
            reviewHigherFee = anyOrNull(),
            recheckBeforeSubmission = any(),
            onPrepared = any(),
            paykitAttemptId = anyOrNull(),
        )
    }

    private suspend fun stubOnchainSend(
        address: String,
        sats: ULong,
        result: Result<OnchainSendOutcome>,
        invokeBeforeSendAttempt: Boolean = true,
        broadcastTxId: String? = null,
        beforeRecheck: (() -> Unit)? = null,
        ended: CompletableDeferred<Unit>? = null,
    ) {
        whenever {
            lightningRepo.sendOnChain(
                address = any(),
                sats = any(),
                speed = anyOrNull(),
                utxosToSpend = anyOrNull(),
                feeRates = anyOrNull(),
                isTransfer = any(),
                channelId = anyOrNull(),
                isMaxAmount = any(),
                tags = any(),
                beforeSendAttempt = any(),
                onBroadcast = any(),
                requestId = anyOrNull(),
                orderId = anyOrNull(),
                transferContext = anyOrNull(),
                payerIdentity = anyOrNull(),
                paymentDeadlineAt = anyOrNull(),
                contactPublicKey = anyOrNull(),
                approvedMiningFeeSats = anyOrNull(),
                reviewHigherFee = anyOrNull(),
                recheckBeforeSubmission = any(),
                onPrepared = any(),
                paykitAttemptId = anyOrNull(),
            )
        }.doSuspendableAnswer { invocation ->
            kotlin.check(invocation.getArgument<String>(0) == address)
            kotlin.check(invocation.getArgument<Long>(1).toULong() == sats)
            runSuspendCatching {
                if (invokeBeforeSendAttempt) invocation.getArgument<suspend () -> Unit>(9)()
                ended?.await()
                beforeRecheck?.let {
                    it()
                    runSuspendCatching { invocation.getArgument<suspend () -> Unit>(19)() }
                        .getOrElse { error -> throw OnchainSendNotDispatchedError(error) }
                }
                if (broadcastTxId != null) invocation.getArgument<suspend (String) -> Unit>(10)(broadcastTxId)
                result.getOrThrow()
            }
        }
    }

    private fun enableQuickPay(canApply: Boolean = true, thresholdSats: ULong? = null) {
        settingsData.value = SettingsData(isQuickPayEnabled = true, quickPayAmount = 5)
        whenever { quickPayRepo.canApply(any<ULong>()) }.thenReturn(Result.success(canApply))
        thresholdSats?.let {
            whenever(currencyRepo.convertFiatToSats(5.0, "USD")).thenReturn(Result.success(it))
        }
    }

    private suspend fun stubLnurlPayment(bolt11: String, description: String?, payResult: Result<String>) {
        val data = LnurlPayData(
            uri = "lnurl1comment",
            callback = "https://example.com/callback",
            minSendable = 1_000uL,
            maxSendable = 100_000_000uL,
            metadataStr = "[]",
            commentAllowed = 100u,
            allowsNostr = false,
            nostrPubkey = null,
        )
        balanceState.value = BalanceState(maxSendLightningSats = 100_000u)
        whenever { lightningRepo.fetchLnurlInvoice(data, 1_000_000uL, "thanks") }
            .thenReturn(Result.success(lightningInvoice(bolt11, amountSats = 0uL).copy(description = description)))
        whenever { lightningRepo.payInvoice(bolt11 = bolt11, sats = 1_000uL) }.thenReturn(payResult)
        whenever { activityRepo.savePendingLightningMessage(any(), any()) }.thenReturn(Result.success(Unit))
        whenever { activityRepo.setLightningMessageIfEmpty(any(), any()) }.thenReturn(Result.success(Unit))
        whenever { activityRepo.clearPendingLightningMessage(any()) }.thenReturn(Result.success(Unit))
        setSendState(
            SendUiState(
                address = data.uri,
                amount = 1_000uL,
                payMethod = SendMethod.LIGHTNING,
                lnurl = LnurlParams.LnurlPay(data),
                comment = "thanks",
            ),
        )
    }

    private suspend fun stubLightningScan(bolt11: String, amountSats: ULong, payeeNodeId: ByteArray? = null) {
        whenever { coreService.decode(bolt11) }
            .thenReturn(Scanner.Lightning(lightningInvoice(bolt11, amountSats, payeeNodeId)))
        whenever(lightningRepo.canSend(amountSats)).thenReturn(true)
    }

    private suspend fun stubUnifiedScan(uri: String, bolt11: String, amountSats: ULong, payeeNodeId: ByteArray?) {
        balanceState.value = BalanceState(maxSendOnchainSats = 100_000u)
        whenever { coreService.decode(uri) }.thenReturn(
            Scanner.OnChain(
                OnChainInvoice(
                    address = REGTEST_ADDRESS,
                    amountSatoshis = amountSats,
                    label = null,
                    message = null,
                    params = mapOf("lightning" to bolt11),
                )
            )
        )
        whenever(coreService.validateBitcoinAddress(REGTEST_ADDRESS)).thenReturn(
            ValidationResult(
                address = REGTEST_ADDRESS,
                network = NetworkType.REGTEST,
                addressType = AddressType.P2WPKH,
            )
        )
        stubLightningScan(bolt11 = bolt11, amountSats = amountSats, payeeNodeId = payeeNodeId)
    }

    private suspend fun stubBip21Scan(uri: String) {
        balanceState.value = BalanceState(maxSendOnchainSats = 100_000uL)
        whenever { coreService.decode(uri) }.thenReturn(
            Scanner.OnChain(
                OnChainInvoice(
                    address = REGTEST_ADDRESS,
                    amountSatoshis = 3500uL,
                    label = null,
                    message = "bitcoin:donation",
                    params = mapOf("message" to "bitcoin:donation"),
                )
            )
        )
        whenever(coreService.validateBitcoinAddress(REGTEST_ADDRESS)).thenReturn(
            ValidationResult(
                address = REGTEST_ADDRESS,
                network = NetworkType.REGTEST,
                addressType = AddressType.P2WPKH,
            )
        )
    }

    private fun nonOnchainPaymentScans() = listOf(
        "lnbcrt1hardware" to Scanner.Lightning(lightningInvoice("lnbcrt1hardware", 1_000uL)),
        "lnurl1hardware" to Scanner.LnurlPay(
            LnurlPayData(
                uri = "lnurl1hardware",
                callback = "https://example.com/callback",
                minSendable = 1_000uL,
                maxSendable = 100_000uL,
                metadataStr = "[]",
                commentAllowed = null,
                allowsNostr = false,
                nostrPubkey = null,
            )
        ),
    )

    private fun lightningInvoice(
        bolt11: String,
        amountSats: ULong,
        payeeNodeId: ByteArray? = null,
    ) = LightningInvoice(
        bolt11 = bolt11,
        paymentHash = byteArrayOf(1, 2, 3),
        amountSatoshis = amountSats,
        timestampSeconds = 0u,
        expirySeconds = 86_400u,
        isExpired = false,
        description = "",
        networkType = NetworkType.REGTEST,
        payeeNodeId = payeeNodeId,
    )

    private fun enablePaykitUi() {
        isPaykitEnabled.value = true
    }

    private suspend fun TestScope.scanSignup(authUrl: String = signupAuthUrl) {
        sut.showScannerSheet()
        advanceUntilIdle()
        sut.onScannerSheetResult(authUrl)
        advanceUntilIdle()
    }

    private fun samRockSetupRequest() = SamRockSetupRequest(
        postUrl = "https://btcpay.example.com/plugins/store/samrock/protocol?setup=btc-chain&otp=secret",
        storeId = "store",
        otp = "secret",
        requestedMethods = setOf(SamRockPaymentMethod.BTC_ONCHAIN),
        hasUnknownMethods = false,
        hostDisplayName = "btcpay.example.com",
        logDescription = "https://btcpay.example.com/plugins/store/samrock/protocol",
    )

    private fun screenIntent(vararg segments: String): Intent {
        val uri = mock<Uri> {
            on { toString() }.thenReturn("bitkit://screen/${segments.joinToString("/")}")
            on { scheme }.thenReturn("bitkit")
            on { host }.thenReturn("screen")
            on { pathSegments }.thenReturn(segments.toList())
        }
        return mock {
            on { action }.thenReturn(Intent.ACTION_VIEW)
            on { data }.thenReturn(uri)
        }
    }

    private fun legacyRecoveryModeIntent(): Intent {
        val uri = mock<Uri> {
            on { toString() }.thenReturn("bitkit://recovery-mode")
            on { scheme }.thenReturn("bitkit")
            on { host }.thenReturn("recovery-mode")
            on { pathSegments }.thenReturn(emptyList())
        }
        return mock {
            on { action }.thenReturn(Intent.ACTION_VIEW)
            on { data }.thenReturn(uri)
        }
    }

    private fun nfcTagIntent(value: String): Intent {
        val uri = mock<Uri> {
            on { toString() }.thenReturn(value)
            on { scheme }.thenReturn(value.substringBefore(':'))
        }
        return mock {
            on { action }.thenReturn(NfcAdapter.ACTION_NDEF_DISCOVERED)
            on { data }.thenReturn(uri)
        }
    }

    private fun samRockIntent(url: String): Intent {
        val uri = mock<Uri> {
            on { toString() }.thenReturn(url)
            on { scheme }.thenReturn("https")
            on { host }.thenReturn("btcpay.example.com")
            on { path }.thenReturn("/plugins/store/samrock/protocol")
        }
        return mock {
            on { action }.thenReturn(Intent.ACTION_VIEW)
            on { data }.thenReturn(uri)
        }
    }

    private fun samRockDeepLink(setupUrl: String): String {
        return "bitkit://btcpay/samrock?url=${setupUrl.urlEncode()}"
    }

    private fun String.urlEncode(): String {
        return URLEncoder.encode(this, StandardCharsets.UTF_8.name()).replace("+", "%20")
    }

    private fun recoveryModeIntent(action: String = Intent.ACTION_VIEW): Intent {
        val uri = mock<Uri> {
            on { toString() }.thenReturn("bitkit://recovery-mode")
            on { scheme }.thenReturn("bitkit")
            on { host }.thenReturn("recovery-mode")
            on { pathSegments }.thenReturn(emptyList())
        }
        return mock {
            on { this.action }.thenReturn(action)
            on { data }.thenReturn(uri)
        }
    }

    @Test
    fun `the swipe keeps running while its payment is in flight`() = test {
        val bolt11 = "lnbcrt1lockedpayment"
        val paid = CompletableDeferred<Result<String>>()
        whenever(lightningRepo.payInvoice(bolt11 = bolt11, sats = null)).doSuspendableAnswer { paid.await() }
        setSendState(
            SendUiState(
                address = bolt11,
                amount = 60_000uL,
                payMethod = SendMethod.LIGHTNING,
                decodedInvoice = lightningInvoice(bolt11, 60_000uL),
            ),
        )

        sut.setSendEvent(SendEvent.PayConfirmed)
        runCurrent()
        assertTrue(sut.isSendSwipeRunning.value)

        paid.complete(Result.failure(Exception("route not found")))
        advanceUntilIdle()

        assertFalse(sut.isSendSwipeRunning.value)
    }

    @Test
    fun `a swipe of a closed send holds nothing`() = test {
        val bolt11 = "lnbcrt1closedpayment"
        val paid = CompletableDeferred<Result<String>>()
        whenever(lightningRepo.payInvoice(bolt11 = bolt11, sats = null)).doSuspendableAnswer { paid.await() }
        sut.showSheet(Sheet.Send(SendRoute.Confirm))
        runCurrent()
        setSendState(
            SendUiState(
                address = bolt11,
                amount = 60_000uL,
                payMethod = SendMethod.LIGHTNING,
                decodedInvoice = lightningInvoice(bolt11, 60_000uL),
            ),
        )

        sut.setSendEvent(SendEvent.PayConfirmed)
        runCurrent()
        assertTrue(sut.isSendSwipeRunning.value)
        sut.hideSheet()
        // A payment still finishing for the closed send holds no later send's confirm
        assertFalse(sut.isSendSwipeRunning.value)
        paid.complete(Result.failure(Exception("route not found")))
        advanceUntilIdle()

        assertFalse(sut.isSendSwipeRunning.value)
    }

    @Test
    fun `a hardware confirm while the fee refreshes clears the pay confirmation`() = test {
        setSendState(
            SendUiState(
                address = "bcrt1qverifyhardware",
                amount = 60_000uL,
                isAmountInputValid = true,
                payMethod = SendMethod.ONCHAIN,
                hardwareWalletId = "hardware-wallet",
                onchainFeeUi = OnchainFeeUi(sats = 150, isLoading = true),
                shouldConfirmPay = true,
            ),
        )

        sut.setSendEvent(SendEvent.PayConfirmed)
        advanceUntilIdle()

        assertFalse(sut.sendUiState.value.shouldConfirmPay)
    }

    @Test
    fun `a scan while the node starts uses QuickPay without the channel wait when Spark covers the amount`() = test {
        val bolt11 = "lnbcrt1quickpaysparkstarting"
        enableQuickPay()
        stubLightningScan(bolt11 = bolt11, amountSats = 500u)
        whenever(lightningRepo.canSendWithSpark(500u)).thenReturn(true)
        whenever(lightningRepo.lightningState)
            .thenReturn(MutableStateFlow(LightningState(nodeLifecycleState = NodeLifecycleState.Starting)))

        sut.onScanResult(bolt11)
        advanceUntilIdle()

        verify(lightningRepo, never()).waitForUsableChannels(any())
        assertEquals(QuickPayData.Bolt11(sats = 500u, bolt11 = bolt11), sut.quickPayData.value?.data)
        assertEquals(Sheet.Send(SendRoute.QuickPay), sut.currentSheet.value)
    }

    @Test
    fun `a fixed lnurl scan while the node starts uses QuickPay without the channel wait when Spark covers`() = test {
        val input = "lnurl1quickpaysparkstarting"
        val data =
            LnurlPayData(input, "https://example.com/callback", 1_000_000uL, 1_000_000uL, "[]", null, false, null)
        enableQuickPay()
        whenever(coreService.decode(input)).thenReturn(Scanner.LnurlPay(data))
        whenever(lightningRepo.canSend(1_000u)).thenReturn(true)
        whenever(lightningRepo.canSendWithSpark(1_000u)).thenReturn(true)
        whenever(lightningRepo.lightningState)
            .thenReturn(MutableStateFlow(LightningState(nodeLifecycleState = NodeLifecycleState.Starting)))

        sut.onScanResult(input)
        advanceUntilIdle()

        verify(lightningRepo, never()).waitForUsableChannels(any())
        assertEquals(QuickPayData.LnurlPay(sats = 1_000u, data = data), sut.quickPayData.value?.data)
    }

    @Test
    fun `a unified scan while the node starts uses QuickPay without the channel wait when Spark covers`() = test {
        val bolt11 = "lnbcrt1quickpaysparkunified"
        val uri = "bitcoin:$REGTEST_ADDRESS?amount=0.0002&lightning=$bolt11"
        enableQuickPay()
        stubUnifiedScan(uri = uri, bolt11 = bolt11, amountSats = 20_000u, payeeNodeId = FOREIGN_NODE_ID.fromHex())
        whenever(lightningRepo.canSendWithSpark(20_000u)).thenReturn(true)
        whenever(lightningRepo.lightningState)
            .thenReturn(MutableStateFlow(LightningState(nodeLifecycleState = NodeLifecycleState.Starting)))

        sut.onScanResult(uri)
        advanceUntilIdle()

        verify(lightningRepo, never()).waitForUsableChannels(any())
        assertEquals(QuickPayData.Bolt11(sats = 20_000u, bolt11 = bolt11), sut.quickPayData.value?.data)
    }

    @Test
    fun `the review of a fixed amount takes a swipe once QuickPay is ruled out`() = test {
        val lnurl = "lnurl1quickpayundecided"
        val data =
            LnurlPayData(lnurl, "https://example.com/callback", 1_000_000uL, 1_000_000uL, "[]", null, false, null)
        val bolt11 = "lnbcrt1quickpayundecided"
        val uri = "bitcoin:$REGTEST_ADDRESS?amount=0.0002&lightning=$bolt11"
        enableQuickPay()
        stubUnifiedScan(uri = uri, bolt11 = bolt11, amountSats = 20_000u, payeeNodeId = FOREIGN_NODE_ID.fromHex())
        whenever(coreService.decode(lnurl)).thenReturn(Scanner.LnurlPay(data))
        whenever(lightningRepo.canSend(1_000u)).thenReturn(true)
        for (link in listOf(lnurl, uri)) {
            for (answer in listOf(Result.success(false), Result.failure<Boolean>(AppError("No rate")))) {
                val decided = CompletableDeferred<Unit>()
                whenever { quickPayRepo.canApply(any<ULong>()) }.doSuspendableAnswer {
                    decided.await()
                    answer
                }

                sut.onScanResult(link)
                advanceUntilIdle()
                assertTrue(sut.sendUiState.value.amount > 0uL, link)
                assertFalse(sut.sendUiState.value.canSwipeToPay(), link)

                decided.complete(Unit)
                advanceUntilIdle()
                assertNull(sut.quickPayData.value, link)
                assertTrue(sut.sendUiState.value.canSwipeToPay(), link)
            }
        }
    }

    @Test
    fun `a fixed LNURL is paid at the amount its review shows`() = test {
        val lnurl = "lnurl1fixedamount"
        val data =
            LnurlPayData(lnurl, "https://example.com/callback", 1_000_000uL, 1_000_000uL, "[]", null, false, null)
        val decided = CompletableDeferred<Unit>()
        enableQuickPay()
        balanceState.value = BalanceState(maxSendLightningSats = 100_000u)
        whenever(coreService.decode(lnurl)).thenReturn(Scanner.LnurlPay(data))
        whenever(lightningRepo.canSend(any())).thenReturn(true)
        whenever { lightningRepo.fetchLnurlInvoice(any(), any(), anyOrNull()) }
            .thenReturn(Result.success(lightningInvoice("lnbcrt1fixedamount", 1_000u)))
        whenever { lightningRepo.payInvoice(any(), anyOrNull(), anyOrNull(), any()) }.thenReturn(Result.success("paid"))
        whenever { quickPayRepo.canApply(any<ULong>()) }.doSuspendableAnswer {
            decided.await()
            Result.success(false)
        }
        sut.showSheet(Sheet.Send(SendRoute.Amount))
        advanceUntilIdle()
        sut.onScanResult(lnurl)
        advanceUntilIdle()
        sut.setSendEvent(SendEvent.AmountChange(10u))
        advanceUntilIdle()
        decided.complete(Unit)
        advanceUntilIdle()

        assertTrue(sut.sendUiState.value.canSwipeToPay())
        val reviewedMsats = sut.sendUiState.value.amount * 1_000uL
        confirmCurrentPayment()
        verify(lightningRepo).fetchLnurlInvoice(any(), eq(reviewedMsats), anyOrNull())
        verify(lightningRepo).payInvoice(eq("lnbcrt1fixedamount"), anyOrNull(), anyOrNull(), any())
        assertEquals(1_000_000uL, reviewedMsats)
    }

    @Test
    fun `an LNURL without a fitting invoice isn't paid, and says why`() = test {
        val lnurl = "lnurl1fixedamount"
        val data =
            LnurlPayData(lnurl, "https://example.com/callback", 1_000_000uL, 1_000_000uL, "[]", null, false, null)
        val fetchError = "Error fetching lnurl invoice"
        val mismatch = "The payment details did not match the request. Payment cancelled."
        whenever(context.getString(R.string.wallet__error_lnurl_invoice_fetch)).thenReturn(fetchError)
        whenever(context.getString(R.string.wallet__payment_request_mismatch)).thenReturn(mismatch)
        balanceState.value = BalanceState(maxSendLightningSats = 100_000u)
        whenever(coreService.decode(lnurl)).thenReturn(Scanner.LnurlPay(data))
        whenever(lightningRepo.canSend(any())).thenReturn(true)

        for ((error, message) in listOf(
            AppError("No answer") to fetchError,
            LnurlPayInvoiceMismatchError() to mismatch,
        )) {
            whenever { lightningRepo.fetchLnurlInvoice(any(), any(), anyOrNull()) }.thenReturn(Result.failure(error))
            sut.showSheet(Sheet.Send(SendRoute.Amount))
            advanceUntilIdle()
            sut.onScanResult(lnurl)
            advanceUntilIdle()

            clearInvocations(toastManager)
            confirmCurrentPayment()
            advanceUntilIdle()

            verify(toastManager).enqueue(check { assertEquals(message, it.description) })
        }
        verify(lightningRepo, never()).payInvoice(any(), anyOrNull(), anyOrNull(), any())
    }

    @Test
    fun `a fixed withdrawal receives the amount its confirmation shows`() = test {
        whenever(coreService.decode("lnurl1chosen"))
            .thenReturn(withdrawal("lnurl1chosen", min = 1_000_000uL, max = 50_000_000uL))
        whenever(coreService.decode("lnurl1fixed"))
            .thenReturn(withdrawal("lnurl1fixed", min = 5_000_000uL, max = 5_000_000uL))
        whenever(lightningRepo.createInvoiceMsats(any(), any(), any())).thenReturn(Result.success("lnbcrt1withdraw"))
        whenever(lightningRepo.requestLnurlWithdraw(any(), any(), any()))
            .thenReturn(Result.success(LnurlWithdrawResponse(status = "OK")))
        sut.showSheet(Sheet.Send(SendRoute.Amount))
        advanceUntilIdle()
        sut.onScanResult("lnurl1chosen")
        advanceUntilIdle()
        sut.setSendEvent(SendEvent.AmountChange(20_000u))
        advanceUntilIdle()
        assertEquals(20_000uL, sut.sendUiState.value.amount)
        assertTrue(sut.sendUiState.value.isAmountEditable)

        sut.onScanResult("lnurl1fixed")
        advanceUntilIdle()
        assertFalse(sut.sendUiState.value.isAmountEditable)
        sut.setSendEvent(SendEvent.AmountChange(1_000u))
        advanceUntilIdle()

        assertEquals(5_000uL, sut.sendUiState.value.amount)
        sut.onConfirmWithdraw()
        advanceUntilIdle()
        verify(lightningRepo).createInvoiceMsats(eq(5_000_000uL), any(), any())
    }

    private fun withdrawal(uri: String, min: ULong, max: ULong) = Scanner.LnurlWithdraw(
        LnurlWithdrawData(
            uri = uri,
            callback = "https://lnurl.test/withdraw",
            k1 = uri,
            defaultDescription = "withdraw",
            minWithdrawable = min,
            maxWithdrawable = max,
            tag = "withdraw",
        ),
    )

    @Test
    fun `a fixed withdrawal keeps its amount`() = test {
        keepsItsAmount(withdrawal("lnurl1fixedwithdrawal", min = 5_000_000uL, max = 5_000_000uL))
    }

    @Test
    fun `a withdrawal whose range has one whole amount keeps it`() = test {
        keepsItsAmount(withdrawal("lnurl1onewhole", min = 4_999_500uL, max = 5_000_500uL))
    }

    @Test
    fun `a fixed LNURL payment keeps its amount`() = test {
        val data = LnurlPayData("lnurl1fixed", "https://example.com", 5_000_000uL, 5_000_000uL, "[]", null, false, null)
        whenever(lightningRepo.canSend(any())).thenReturn(true)
        keepsItsAmount(Scanner.LnurlPay(data))
        assertTrue(sut.sendUiState.value.isAmountInputValid)
    }

    private suspend fun TestScope.keepsItsAmount(scan: Scanner) {
        whenever(coreService.decode("lnurl1one")).thenReturn(scan)
        sut.showSheet(Sheet.Send(SendRoute.Amount))
        advanceUntilIdle()
        sut.onScanResult("lnurl1one")
        advanceUntilIdle()

        sut.setSendEvent(SendEvent.AmountReset)
        advanceUntilIdle()

        assertEquals(5_000uL, sut.sendUiState.value.amount)
        assertFalse(sut.sendUiState.value.isAmountEditable)
    }

    @Test
    fun `a fixed LNURL reviewed at another amount fetches no invoice`() = test {
        val data = LnurlPayData(
            uri = "lnurl1fixedreview",
            callback = "https://example.com/callback",
            minSendable = 1_000_000uL,
            maxSendable = 1_000_000uL,
            metadataStr = "[]",
            commentAllowed = null,
            allowsNostr = false,
            nostrPubkey = null,
        )
        whenever(context.getString(any())).thenReturn("text")
        balanceState.value = BalanceState(maxSendLightningSats = 100_000u)
        whenever(lightningRepo.canSend(any())).thenReturn(true)
        whenever { lightningRepo.fetchLnurlInvoice(any(), any(), anyOrNull()) }
            .thenReturn(Result.failure(AppError("No invoice")))
        for (amount in listOf(10uL, 1_000uL)) {
            setSendState(
                SendUiState(
                    amount = amount,
                    isAmountInputValid = true,
                    payMethod = SendMethod.LIGHTNING,
                    lnurl = LnurlParams.LnurlPay(data),
                ),
            )
            sut.sendEffect.test {
                sut.setSendEvent(SendEvent.PayConfirmed)
                advanceUntilIdle()
                if (amount == 10uL) assertEquals(SendEffect.ReviewAgain, expectMostRecentItem())
                cancelAndIgnoreRemainingEvents()
            }
            verify(lightningRepo, times(if (amount == 1_000uL) 1 else 0)).fetchLnurlInvoice(any(), any(), anyOrNull())
        }
    }

    @Test
    fun `an LNURL is paid only at an amount it accepts`() = test {
        whenever(context.getString(any())).thenReturn("text")
        balanceState.value = BalanceState(maxSendLightningSats = 100_000u)
        whenever(lightningRepo.canSend(any())).thenReturn(true)
        var invoices = 0
        whenever { lightningRepo.fetchLnurlInvoice(any(), any(), anyOrNull()) }
            .doSuspendableAnswer { Result.success(lightningInvoice("lnbcrt1accepted${invoices++}", 1_000u)) }
        whenever { lightningRepo.payInvoice(any(), anyOrNull(), anyOrNull(), any()) }.thenReturn(Result.success("paid"))
        val fixed = lnurlWithin(minSendable = 1_000_000u, maxSendable = 1_000_000u)
        val fractional = lnurlWithin(minSendable = 1_000_500u, maxSendable = 1_000_500u)
        val range = lnurlWithin(minSendable = 1_000_000u, maxSendable = 3_000_000u)

        for ((lnurl, amount) in listOf(fixed to 100uL, fractional to 1_000uL, range to 999uL, range to 3_001uL)) {
            setSendState(lnurlReview(lnurl, amount))
            sut.setSendEvent(SendEvent.PayConfirmed)
            advanceUntilIdle()
        }
        verify(lightningRepo, never()).fetchLnurlInvoice(any(), any(), anyOrNull())

        val accepted = listOf(
            Triple(fixed, 1_000uL, 1_000_000uL),
            Triple(fractional, 1_001uL, 1_000_500uL),
            Triple(range, 3_000uL, 3_000_000uL),
        )
        for ((lnurl, amount, amountMsats) in accepted) {
            setSendState(lnurlReview(lnurl, amount))
            sut.setSendEvent(SendEvent.PayConfirmed)
            advanceUntilIdle()
            verify(lightningRepo).fetchLnurlInvoice(eq(lnurl), eq(amountMsats), anyOrNull())
        }
        verify(lightningRepo, times(accepted.size)).payInvoice(any(), anyOrNull(), anyOrNull(), any())
    }

    @Test
    fun `an LNURL whose amount is another one after the swipe is reviewed again before it is paid`() = test {
        val invoice = lightningInvoice("lnbcrt1swiped", 1_000u)
        val lnurl = lnurlWithin(minSendable = 1_000_000u, maxSendable = 3_000_000u)
        whenever(context.getString(any())).thenReturn("text")
        balanceState.value = BalanceState(maxSendLightningSats = 100_000u)
        whenever(lightningRepo.canSend(any())).thenReturn(true)
        val changesAmount = { setSendState(sut.sendUiState.value.copy(amount = 2_000u)) }
        whenever { lightningRepo.fetchLnurlInvoice(any(), any(), anyOrNull()) }.doSuspendableAnswer {
            changesAmount()
            Result.success(invoice)
        }
        for (isChangedBefore in listOf(true, false)) {
            setSendState(lnurlReview(lnurl, amount = 1_000u))
            swipeToPay()
            advanceUntilIdle()
            acceptWarnings()

            sut.sendEffect.test {
                if (isChangedBefore) changesAmount()
                sut.setSendEvent(SendEvent.PayConfirmed)
                advanceUntilIdle()
                assertEquals(SendEffect.ReviewAgain, expectMostRecentItem())
            }
            val fetches = if (isChangedBefore) 0 else 1
            verify(lightningRepo, times(fetches)).fetchLnurlInvoice(any(), any(), anyOrNull())
        }
        verify(lightningRepo, never()).payInvoice(any(), anyOrNull(), anyOrNull(), any())
    }

    private fun lnurlWithin(minSendable: ULong, maxSendable: ULong) = LnurlPayData(
        uri = "lnurl1within$minSendable$maxSendable",
        callback = "https://example.com/callback",
        minSendable = minSendable,
        maxSendable = maxSendable,
        metadataStr = "[]",
        commentAllowed = null,
        allowsNostr = false,
        nostrPubkey = null,
    )

    private fun lnurlReview(lnurl: LnurlPayData, amount: ULong) = SendUiState(
        amount = amount,
        isAmountInputValid = true,
        payMethod = SendMethod.LIGHTNING,
        lnurl = LnurlParams.LnurlPay(lnurl),
    )

    @Test
    fun `a fixed-amount scan with QuickPay off does not wait for channels whose peer is offline`() = test {
        val bolt11 = "lnbcrt1quickpayoffpeeroffline"
        val uri = "bitcoin:$REGTEST_ADDRESS?amount=0.0002&lightning=$bolt11"
        stubUnifiedScan(uri = uri, bolt11 = bolt11, amountSats = 20_000u, payeeNodeId = FOREIGN_NODE_ID.fromHex())
        val offlinePeerChannel = mock<ChannelDetails> { on { isUsable } doReturn false }
        whenever(lightningRepo.lightningState).thenReturn(
            MutableStateFlow(
                LightningState(
                    nodeLifecycleState = NodeLifecycleState.Running,
                    channels = persistentListOf(offlinePeerChannel),
                )
            )
        )

        sut.onScanResult(uri)
        advanceUntilIdle()

        // The unified scan's own Lightning check waits once; QuickPay, off here, must not wait a second time.
        verify(lightningRepo, times(1)).waitForUsableChannels()
        assertEquals(bolt11, sut.sendUiState.value.decodedInvoice?.bolt11)
    }

    @Test
    fun `a withdrawal finishing after its send closed leaves the next send alone`() = test {
        for (succeeds in listOf(true, false)) {
            val withdraw = LnurlWithdrawData(
                uri = "lnurl",
                callback = "https://lnurl.test/withdraw",
                k1 = "k1-$succeeds",
                defaultDescription = "withdraw",
                minWithdrawable = 1_000_000u,
                maxWithdrawable = 1_000_000u,
                tag = "withdraw",
            )
            val result = CompletableDeferred<Result<LnurlWithdrawResponse>>()
            whenever(lightningRepo.createInvoiceMsats(any(), any(), any()))
                .thenReturn(Result.success("lnbcrt1withdraw"))
            whenever(lightningRepo.requestLnurlWithdraw(any(), any(), any())).doSuspendableAnswer { result.await() }
            sut.showSheet(Sheet.Send(SendRoute.WithdrawConfirm))
            runCurrent()
            setSendState(SendUiState(payMethod = SendMethod.LIGHTNING, lnurl = LnurlParams.LnurlWithdraw(withdraw)))

            sut.sendEffect.test {
                sut.onConfirmWithdraw()
                runCurrent()
                sut.hideSheet()
                runCurrent()
                sut.showSheet(Sheet.Send(SendRoute.Recipient))
                runCurrent()
                result.complete(
                    if (succeeds) Result.success(LnurlWithdrawResponse(status = "OK")) else Result.failure(Exception())
                )
                runCurrent()
                expectNoEvents()
            }

            assertEquals(Sheet.Send(SendRoute.Recipient), sut.currentSheet.value, "succeeds=$succeeds")
            sut.hideSheet()
            runCurrent()
        }
    }

    @Test
    fun `a withdrawal finishing after the payer left its confirm closes on success and toasts a failure`() = test {
        for (succeeds in listOf(true, false)) {
            for (nextVisit in listOf(null, "confirm-again")) {
                val withdraw = LnurlWithdrawData(
                    uri = "lnurl",
                    callback = "https://lnurl.test/withdraw",
                    k1 = "k1-$succeeds-$nextVisit",
                    defaultDescription = "withdraw",
                    minWithdrawable = 1_000_000u,
                    maxWithdrawable = 1_000_000u,
                    tag = "withdraw",
                )
                val result = CompletableDeferred<Result<LnurlWithdrawResponse>>()
                whenever(lightningRepo.createInvoiceMsats(any(), any(), any()))
                    .thenReturn(Result.success("lnbcrt1withdraw"))
                whenever(lightningRepo.requestLnurlWithdraw(any(), any(), any()))
                    .doSuspendableAnswer { result.await() }
                sut.showSheet(Sheet.Send(SendRoute.WithdrawConfirm))
                runCurrent()
                setSendState(SendUiState(payMethod = SendMethod.LIGHTNING, lnurl = LnurlParams.LnurlWithdraw(withdraw)))
                sut.onWithdrawConfirmVisit("confirm")
                clearInvocations(toastManager)

                sut.sendEffect.test {
                    sut.onConfirmWithdraw()
                    runCurrent()
                    assertTrue(sut.sendUiState.value.isLoading)
                    // Back to Amount, and for the second visit on to a new Confirm
                    sut.onWithdrawConfirmVisit(null)
                    if (nextVisit != null) sut.onWithdrawConfirmVisit(nextVisit)
                    result.complete(
                        if (succeeds) {
                            Result.success(LnurlWithdrawResponse(status = "OK"))
                        } else {
                            Result.failure(Exception())
                        }
                    )
                    runCurrent()
                    expectNoEvents()
                }

                val case = "succeeds=$succeeds nextVisit=$nextVisit"
                assertFalse(sut.sendUiState.value.isLoading, case)
                val toasts = argumentCaptor<Toast>()
                verify(toastManager, atLeast(1)).enqueue(toasts.capture())
                if (succeeds) {
                    // The withdrawal is done and its k1 spent, so its Send closes
                    assertNull(sut.currentSheet.value, case)
                    assertEquals(Toast.ToastType.SUCCESS, toasts.lastValue.type, case)
                } else {
                    assertEquals(Sheet.Send(SendRoute.WithdrawConfirm), sut.currentSheet.value, case)
                    assertEquals(Toast.ToastType.ERROR, toasts.lastValue.type, case)
                    sut.hideSheet()
                    runCurrent()
                }
            }
        }
    }

    @Test
    fun `the first savings sync reselects coins picked from the cached wallet`() = test {
        val nodeState = MutableStateFlow(LightningState(nodeLifecycleState = NodeLifecycleState.Running))
        whenever(lightningRepo.lightningState).thenReturn(nodeState)
        sut = createViewModel()
        runCurrent()
        val cachedUtxos = persistentListOf(mock<SpendableUtxo>())
        val syncedUtxos = persistentListOf(mock<SpendableUtxo>())
        whenever(lightningRepo.determineUtxosToSpend(any(), any())).thenReturn(syncedUtxos)
        balanceState.value = BalanceState(maxSendOnchainSats = 100_000u)
        sut.showSheet(Sheet.Send(SendRoute.Confirm))
        runCurrent()
        setSendState(
            SendUiState(
                address = "bcrt1qtest",
                amount = 10_000u,
                payMethod = SendMethod.ONCHAIN,
                selectedUtxos = cachedUtxos,
            ),
        )

        nodeState.value = LightningState(nodeLifecycleState = NodeLifecycleState.Running, lastSuccessfulSyncAt = 1L)
        advanceUntilIdle()

        assertEquals(syncedUtxos, sut.sendUiState.value.selectedUtxos)
        verify(lightningRepo).determineUtxosToSpend(eq(10_000uL), any())
    }

    @Test
    fun `the first savings sync lets a savings send be swiped before the cached balance is updated`() = test {
        val nodeState = MutableStateFlow(LightningState(nodeLifecycleState = NodeLifecycleState.Running))
        whenever(lightningRepo.lightningState).thenReturn(nodeState)
        sut = createViewModel()
        runCurrent()
        whenever(lightningRepo.estimateMaxSendOnchain(any(), any(), anyOrNull())).thenReturn(Result.success(99_000uL))
        balanceState.value = BalanceState(maxSendOnchainSats = 0u)
        sut.showSheet(Sheet.Send(SendRoute.Confirm))
        runCurrent()
        // Switched to Savings from a hardware wallet before the sync found its coins
        setSendState(
            SendUiState(
                address = "bcrt1qtest",
                amount = 10_000u,
                isAmountInputValid = false,
                payMethod = SendMethod.ONCHAIN,
            ),
        )

        nodeState.value = LightningState(nodeLifecycleState = NodeLifecycleState.Running, lastSuccessfulSyncAt = 1L)
        advanceUntilIdle()

        assertTrue(sut.sendUiState.value.isAmountInputValid)
        assertTrue(sut.onSendSwipeRelease(sut.sendUiState.value))
    }

    @Test
    fun `the first savings sync shows the fee as loading until it is estimated again`() = test {
        val nodeState = MutableStateFlow(LightningState(nodeLifecycleState = NodeLifecycleState.Running))
        whenever(lightningRepo.lightningState).thenReturn(nodeState)
        val settings = MutableSharedFlow<SettingsData>()
        sut = createViewModel()
        runCurrent()
        balanceState.value = BalanceState(maxSendOnchainSats = 100_000u)
        sut.showSheet(Sheet.Send(SendRoute.Confirm))
        runCurrent()
        setSendState(SendUiState(address = "bcrt1qtest", amount = 10_000u, payMethod = SendMethod.ONCHAIN))
        // The settings read does not return
        whenever(settingsStore.data).thenReturn(settings)

        nodeState.value = LightningState(nodeLifecycleState = NodeLifecycleState.Running, lastSuccessfulSyncAt = 1L)
        runCurrent()

        assertTrue(sut.sendUiState.value.onchainFeeUi.isLoading)
    }

    @Test
    fun `a savings sync ending during an approval refreshes the send only once that ends unpaid`() = test {
        val nodeState = MutableStateFlow(LightningState(nodeLifecycleState = NodeLifecycleState.Running))
        whenever(lightningRepo.lightningState).thenReturn(nodeState)
        sut = createViewModel()
        runCurrent()
        val swipedUtxos = persistentListOf(mock<SpendableUtxo>())
        val syncedUtxos = persistentListOf(mock<SpendableUtxo>())
        whenever(lightningRepo.determineUtxosToSpend(any(), any())).thenReturn(syncedUtxos)
        balanceState.value = BalanceState(maxSendOnchainSats = 100_000u)
        sut.showSheet(Sheet.Send(SendRoute.Confirm))
        runCurrent()
        setSendState(
            SendUiState(
                address = "bcrt1qtest",
                amount = 10_000u,
                isAmountInputValid = true,
                payMethod = SendMethod.ONCHAIN,
                selectedUtxos = swipedUtxos,
                onchainFeeUi = OnchainFeeUi(sats = 141L),
            ),
        )
        // The gesture, before its swipe event arrives
        sut.onSendApprovalChange(true)

        nodeState.value = LightningState(nodeLifecycleState = NodeLifecycleState.Running, lastSuccessfulSyncAt = 1L)
        advanceUntilIdle()
        assertEquals(swipedUtxos, sut.sendUiState.value.selectedUtxos)
        assertEquals(141L, sut.sendUiState.value.onchainFeeUi.sats)
        assertFalse(sut.sendUiState.value.onchainFeeUi.isLoading)

        // The PIN check is cancelled
        sut.onSendApprovalChange(false)
        advanceUntilIdle()
        assertEquals(syncedUtxos, sut.sendUiState.value.selectedUtxos)
        assertFalse(sut.sendUiState.value.onchainFeeUi.isLoading)
    }

    @Test
    fun `a savings sync does not interrupt a hardware max send moving to another speed`() = test {
        val nodeState = MutableStateFlow(LightningState(nodeLifecycleState = NodeLifecycleState.Running))
        whenever(lightningRepo.lightningState).thenReturn(nodeState)
        sut = createViewModel()
        runCurrent()
        val finishMax = CompletableDeferred<Unit>()
        whenever { hwWalletRepo.maxSpendableFunding(any(), any(), any()) }.doSuspendableAnswer {
            finishMax.await()
            Result.success(48_000uL)
        }
        whenever(hwWalletRepo.estimateFundingMiningFee(any(), any(), any(), any())).thenReturn(Result.success(2_000uL))
        sut.showSheet(Sheet.Send(SendRoute.Confirm))
        runCurrent()
        setSendState(
            SendUiState(
                address = REGTEST_ADDRESS,
                amount = 50_000u,
                isAmountInputValid = true,
                payMethod = SendMethod.ONCHAIN,
                speed = TransactionSpeed.Medium,
                hardwareWalletId = HARDWARE_WALLET_ID,
                hardwareAvailableSats = 50_000uL,
                feeRates = FeeRates(fast = 5u, mid = 3u, slow = 1u),
            ),
        )
        sut.setTransactionSpeed(TransactionSpeed.Fast)
        runCurrent()

        nodeState.value = LightningState(nodeLifecycleState = NodeLifecycleState.Running, lastSuccessfulSyncAt = 1L)
        runCurrent()
        finishMax.complete(Unit)
        advanceUntilIdle()

        assertEquals(48_000uL, sut.sendUiState.value.amount)
        assertEquals(2_000L, sut.sendUiState.value.onchainFeeUi.sats)
        // Not estimated again for a sync it does not depend on
        verify(hwWalletRepo).estimateFundingMiningFee(any(), any(), any(), any())
    }

    @Test
    fun `a savings sync during a coin selection continue still opens confirm and then refreshes it`() = test {
        val nodeState = MutableStateFlow(LightningState(nodeLifecycleState = NodeLifecycleState.Running))
        whenever(lightningRepo.lightningState).thenReturn(nodeState)
        sut = createViewModel()
        runCurrent()
        settingsData.value = SettingsData(coinSelectAuto = false)
        balanceState.value = BalanceState(maxSendOnchainSats = 100_000u)
        sut.showSheet(Sheet.Send(SendRoute.CoinSelection))
        runCurrent()
        setSendState(
            SendUiState(
                address = REGTEST_ADDRESS,
                amount = 10_000u,
                isAmountInputValid = true,
                payMethod = SendMethod.ONCHAIN,
            ),
        )
        val finishMax = CompletableDeferred<Unit>()
        whenever(lightningRepo.estimateMaxSendOnchain(any(), any(), anyOrNull())).doSuspendableAnswer {
            finishMax.await()
            Result.success(100_000uL)
        }
        clearInvocations(lightningRepo)

        sut.sendEffect.test {
            sut.setSendEvent(SendEvent.CoinSelectionContinue(listOf(mock())))
            runCurrent()
            nodeState.value = LightningState(nodeLifecycleState = NodeLifecycleState.Running, lastSuccessfulSyncAt = 1L)
            runCurrent()
            finishMax.complete(Unit)
            advanceUntilIdle()

            assertEquals(SendEffect.NavigateToConfirm, awaitItem())
            expectNoEvents()
        }
        verify(lightningRepo, times(2)).estimateMaxSendOnchain(any(), any(), anyOrNull())
    }

    @Test
    fun `a savings sync landing as the swipe is released keeps the max amount the payer saw`() = test {
        val nodeState = MutableStateFlow(LightningState(nodeLifecycleState = NodeLifecycleState.Running))
        whenever(lightningRepo.lightningState).thenReturn(nodeState)
        sut = createViewModel()
        runCurrent()
        whenever(lightningRepo.estimateMaxSendOnchain(any(), any(), anyOrNull())).thenReturn(Result.success(90_000uL))
        balanceState.value = BalanceState(maxSendOnchainSats = 100_000u)
        sut.showSheet(Sheet.Send(SendRoute.Confirm))
        runCurrent()
        setSendState(
            SendUiState(
                address = "bcrt1qtest",
                amount = 50_000u,
                isAmountInputValid = true,
                isMaxAmount = true,
                payMethod = SendMethod.ONCHAIN,
                onchainFeeUi = OnchainFeeUi(sats = 141L),
            ),
        )

        assertTrue(sut.onSendSwipeRelease(sut.sendUiState.value))
        nodeState.value = LightningState(nodeLifecycleState = NodeLifecycleState.Running, lastSuccessfulSyncAt = 1L)
        advanceUntilIdle()

        assertEquals(50_000uL, sut.sendUiState.value.amount)
        assertFalse(sut.sendUiState.value.onchainFeeUi.isLoading)
    }

    @Test
    fun `a swipe on an amount or fee that a savings sync has replaced since is refused`() = test {
        val nodeState = MutableStateFlow(LightningState(nodeLifecycleState = NodeLifecycleState.Running))
        whenever(lightningRepo.lightningState).thenReturn(nodeState)
        sut = createViewModel()
        runCurrent()
        whenever(lightningRepo.estimateMaxSendOnchain(any(), any(), anyOrNull())).thenReturn(Result.success(90_000uL))
        balanceState.value = BalanceState(maxSendOnchainSats = 100_000u)
        sut.showSheet(Sheet.Send(SendRoute.Confirm))
        runCurrent()
        setSendState(
            SendUiState(
                address = "bcrt1qtest",
                amount = 50_000u,
                isAmountInputValid = true,
                isMaxAmount = true,
                payMethod = SendMethod.ONCHAIN,
            ),
        )
        val shown = sut.sendUiState.value

        // The whole refresh ends before the released swipe is handled
        nodeState.value = LightningState(nodeLifecycleState = NodeLifecycleState.Running, lastSuccessfulSyncAt = 1L)
        advanceUntilIdle()

        val refreshed = sut.sendUiState.value
        assertEquals(90_000uL, refreshed.amount)
        assertTrue(refreshed.canSwipeToPay())
        assertFalse(sut.onSendSwipeRelease(shown))
        val otherFee = refreshed.copy(onchainFeeUi = refreshed.onchainFeeUi.copy(sats = 999L))
        assertFalse(sut.onSendSwipeRelease(otherFee))
        assertTrue(sut.onSendSwipeRelease(refreshed))
    }

    @Test
    fun `a released swipe pays from the balance and the amount it was made on`() = test {
        val invoice = lightningInvoice("lnbcrt1otheramount", amountSats = 2_000u)
        balanceState.value = BalanceState(maxSendOnchainSats = 100_000u, maxSendLightningSats = 100_000u)
        whenever(lightningRepo.canSend(any())).thenReturn(true)
        sut.showSheet(Sheet.Send(SendRoute.Confirm))
        advanceUntilIdle()
        val reviewed = SendUiState(
            address = REGTEST_ADDRESS,
            amount = 1_000u,
            fixedOnchainAmount = 1_000u,
            decodedInvoice = invoice,
            isUnified = true,
            isAmountInputValid = true,
            payMethod = SendMethod.ONCHAIN,
            onchainFeeUi = OnchainFeeUi(sats = 141L),
        )
        setSendState(reviewed)
        val shown = sut.sendUiState.value

        assertTrue(sut.onSendSwipeRelease(shown))
        sut.setSendEvent(SendEvent.PaymentMethodSelect(SendFundingSource.Spending))
        advanceUntilIdle()
        assertEquals(1_000uL to SendMethod.ONCHAIN, sut.sendUiState.value.run { amount to payMethod })

        sut.onSendApprovalChange(false)
        sut.setSendEvent(SendEvent.PaymentMethodSelect(SendFundingSource.Spending))
        advanceUntilIdle()
        assertEquals(2_000uL to SendMethod.LIGHTNING, sut.sendUiState.value.run { amount to payMethod })
        assertFalse(sut.onSendSwipeRelease(shown), "The review still showed the other way")
        assertTrue(sut.onSendSwipeRelease(sut.sendUiState.value))
    }

    @Test
    fun `a swipe on another amount, balance, fee, comment or tag than the one to be paid is refused`() = test {
        showReviewPayableBothWays()
        val shown = sut.sendUiState.value

        assertFalse(sut.onSendSwipeRelease(shown.copy(amount = 999u)))
        assertFalse(sut.onSendSwipeRelease(shown.copy(payMethod = SendMethod.LIGHTNING)))
        assertFalse(sut.onSendSwipeRelease(shown.copy(hardwareWalletId = HARDWARE_WALLET_ID)))
        assertFalse(sut.onSendSwipeRelease(shown.copy(comment = "Thanks")))
        assertFalse(sut.onSendSwipeRelease(shown.copy(selectedTags = persistentListOf("Lunch"))))
        assertTrue(sut.onSendSwipeRelease(shown))

        sut.onSendApprovalChange(false)
        setSendState(shown.copy(payMethod = SendMethod.LIGHTNING, lightningFeeSats = 43))
        val estimated = sut.sendUiState.value
        assertFalse(sut.onSendSwipeRelease(estimated.copy(lightningFeeSats = 0)), "The review still showed no fee")
        assertTrue(sut.onSendSwipeRelease(estimated))
    }

    @Test
    fun `a released swipe pays with the comment and tags it was made on`() = test {
        reviewCommentedLnurl()
        val shown = sut.sendUiState.value
        assertTrue(sut.onSendSwipeRelease(shown))

        sut.setSendEvent(commentChange("other"))
        sut.addTagToSelected("late")
        sut.removeTag("Lunch")
        advanceUntilIdle()
        assertEquals(shown, sut.sendUiState.value)
        confirmCurrentPayment()

        verifyBlocking(lightningRepo) { fetchLnurlInvoice(any(), any(), eq("thanks")) }
        verifyBlocking(lightningRepo) { payInvoice(any(), anyOrNull(), anyOrNull(), any()) }
        verifyBlocking(preActivityMetadataRepo) {
            savePreActivityMetadata(
                any(), any(), anyOrNull(), any(), any(), eq(listOf("Lunch")), anyOrNull(), any(), anyOrNull(), any(),
            )
        }
    }

    @Test
    fun `a comment or a tag that changes over a swipe is reviewed again`() = test {
        reviewCommentedLnurl()
        for (change in listOf({ sut.setSendEvent(commentChange("other")) }, { sut.addTagToSelected("late") })) {
            swipeToPay()
            advanceUntilIdle()
            val swiped = sut.sendUiState.value

            change()
            assertNotEquals(swiped, sut.sendUiState.value)
            sut.sendEffect.test {
                sut.setSendEvent(SendEvent.PayConfirmed)
                advanceUntilIdle()
                assertEquals(SendEffect.ReviewAgain, expectMostRecentItem())
            }
        }

        verifyBlocking(lightningRepo, never()) { fetchLnurlInvoice(any(), any(), anyOrNull()) }
    }

    @Test
    fun `a comment stays with the lnurl it was typed for while a fee estimate takes long`() = test {
        val estimated = CompletableDeferred<Result<ULong>>()
        whenever(lightningRepo.estimateRoutingFeesForAmount(any(), any())).doSuspendableAnswer { estimated.await() }
        whenever(lightningRepo.canSend(any())).thenReturn(true)
        balanceState.value = BalanceState(maxSendLightningSats = 100_000u)
        val links = listOf("lnurl1first", "lnurl1second")
        for (link in links) {
            val data = LnurlPayData(link, "https://example.com", 1_000_000uL, 1_000_000uL, "[]", 100u, false, null)
            whenever(coreService.decode(link)).thenReturn(Scanner.LnurlPay(data))
        }
        sut.showSheet(Sheet.Send(SendRoute.Amount))
        advanceUntilIdle()
        val invoice = lightningInvoice("lnbcrt1slowestimate", 0u)
        setSendState(
            SendUiState(
                amount = 1_000u,
                isAmountInputValid = true,
                payMethod = SendMethod.LIGHTNING,
                decodedInvoice = invoice,
            )
        )
        sut.setSendEvent(SendEvent.AmountContinue)
        advanceUntilIdle()
        verifyBlocking(lightningRepo) { estimateRoutingFeesForAmount(any(), any()) }

        sut.onScanResult(links.first())
        advanceUntilIdle()
        val typed = commentChange("for the first")
        sut.setSendEvent(typed)
        assertEquals("for the first", sut.sendUiState.value.comment)
        sut.onScanResult(links.last())
        advanceUntilIdle()
        // Typed on the first review as the second one opened.
        sut.setSendEvent(typed)
        estimated.complete(Result.success(1uL))
        advanceUntilIdle()

        val shown = sut.sendUiState.value
        assertEquals(links.last(), (shown.lnurl as LnurlParams.LnurlPay).data.uri)
        assertEquals("", shown.comment)
    }

    private fun commentChange(comment: String) = SendEvent.CommentChange(comment, sut.sendUiState.value.session)

    /** Shows the review of an LNURL with the comment "thanks" and the tag "Lunch". */
    private suspend fun TestScope.reviewCommentedLnurl() {
        stubLnurlPayment("lnbcrt1swipedcomment", description = null, payResult = Result.success("paid"))
        whenever { lightningRepo.payInvoice(any(), anyOrNull(), anyOrNull(), any()) }.thenReturn(Result.success("paid"))
        whenever {
            preActivityMetadataRepo.savePreActivityMetadata(
                any(), any(), anyOrNull(), any(), any(), any(), anyOrNull(), any(), anyOrNull(), any(),
            )
        }.thenReturn(Result.success(Unit))
        whenever(lightningRepo.canSend(any())).thenReturn(true)
        sut.showSheet(Sheet.Send(SendRoute.Confirm))
        advanceUntilIdle()
        val tags = persistentListOf("Lunch")
        setSendState(sut.sendUiState.value.copy(isAmountInputValid = true, comment = "thanks", selectedTags = tags))
    }

    @Test
    fun `a swipe is refused while a switch of the balance waits, and goes through after it`() = test {
        showReviewPayableBothWays()
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            sut.setSendEvent(SendEvent.PaymentMethodSelect(SendFundingSource.Spending))
            assertFalse(sut.onSendSwipeRelease(sut.sendUiState.value))
            advanceUntilIdle()
            assertEquals(SendMethod.LIGHTNING, sut.sendUiState.value.payMethod)
            assertTrue(sut.onSendSwipeRelease(sut.sendUiState.value))
            sut.onSendApprovalChange(false)

            // This balance is the one shown already, so nothing is switched
            sut.setSendEvent(SendEvent.PaymentMethodSelect(SendFundingSource.Spending))
            assertFalse(sut.onSendSwipeRelease(sut.sendUiState.value))
            advanceUntilIdle()
            assertTrue(sut.onSendSwipeRelease(sut.sendUiState.value))
        } finally {
            Dispatchers.setMain(testDispatcher)
        }
    }

    @Test
    fun `a swipe on an amount that no longer holds as it is handled goes back`() = test {
        showReviewPayableBothWays()
        assertTrue(sut.onSendSwipeRelease(sut.sendUiState.value))
        setSendState(sut.sendUiState.value.copy(isAmountInputValid = false))

        sut.sendEffect.test {
            swipeToPay()
            advanceUntilIdle()
            assertEquals(SendEffect.ReviewAgain, expectMostRecentItem())
        }
        assertFalse(sut.sendUiState.value.shouldConfirmPay)
    }

    @Test
    fun `a max amount that is another one after the swipe is reviewed again before it is paid`() = test {
        val max = swipeMaxAndSync()
        assertEquals(SanityWarning.OVER_HALF_BALANCE, sut.sendUiState.value.showSanityWarningDialog)
        // The screen is built anew while it asks, and the amount is estimated again meanwhile
        sut.onSendApprovalChange(false)
        max.complete(Result.success(55_000uL))
        advanceUntilIdle()
        assertEquals(55_000uL, sut.sendUiState.value.amount)
        sut.onSendApprovalChange(true)

        sut.sendEffect.test {
            acceptWarnings()
            sut.setSendEvent(SendEvent.PayConfirmed)
            advanceUntilIdle()
            assertEquals(SendEffect.ReviewAgain, expectMostRecentItem())
        }
        verifyOnchainSendCount(0)

        sut.onSendApprovalChange(false)
        assertTrue(sut.onSendSwipeRelease(sut.sendUiState.value))
        confirmCurrentPayment()
        verifyOnchainSendCount(1)
        verifyOnchainSendAmount(REGTEST_ADDRESS, 55_000u)
    }

    @Test
    fun `a max amount estimated again as the payment starts is reviewed again and follows the next sync`() = test {
        val max = swipeMaxAndSync()
        acceptWarnings()
        // The screen is built anew while it asks for the PIN, and the estimate ends after the PIN was entered
        sut.onSendApprovalChange(false)
        runCurrent()
        sut.onSendApprovalChange(true)

        sut.sendEffect.test {
            sut.setSendEvent(SendEvent.PayConfirmed)
            runCurrent()
            max.complete(Result.success(55_000uL))
            advanceUntilIdle()
            assertEquals(SendEffect.ReviewAgain, expectMostRecentItem())
        }
        verifyOnchainSendCount(0)
        assertEquals(55_000uL, sut.sendUiState.value.amount)

        whenever(lightningRepo.estimateMaxSendOnchain(any(), any(), anyOrNull())).thenReturn(Result.success(53_000uL))
        sut.onSendApprovalChange(false)
        // The node starts again and syncs once more
        savingsSync.value = LightningState(nodeLifecycleState = NodeLifecycleState.Running)
        runCurrent()
        savingsSync.value = savingsSync.value.copy(lastSuccessfulSyncAt = 2L)
        advanceUntilIdle()
        assertEquals(53_000uL, sut.sendUiState.value.amount)
    }

    @Test
    fun `a balance that is another one after the swipe is reviewed again before it is paid`() = test {
        showReviewPayableBothWays()
        assertTrue(sut.onSendSwipeRelease(sut.sendUiState.value))
        swipeToPay()
        advanceUntilIdle()
        assertTrue(sut.sendUiState.value.shouldConfirmPay)
        // The screen is built anew while it asks for the PIN
        sut.onSendApprovalChange(false)
        sut.setSendEvent(SendEvent.PaymentMethodSelect(SendFundingSource.Spending))
        advanceUntilIdle()
        assertEquals(1_000uL to SendMethod.LIGHTNING, sut.sendUiState.value.run { amount to payMethod })
        sut.onSendApprovalChange(true)

        sut.sendEffect.test {
            sut.setSendEvent(SendEvent.PayConfirmed)
            advanceUntilIdle()
            assertEquals(SendEffect.ReviewAgain, expectMostRecentItem())
        }
        verifyOnchainSendCount(0)
        verify(lightningRepo, never()).payInvoice(any(), anyOrNull())
    }

    /** Shows the review of 1,000 sats from Savings that an invoice of the same amount can pay from Spending. */
    private suspend fun TestScope.showReviewPayableBothWays() {
        balanceState.value = BalanceState(maxSendOnchainSats = 100_000u, maxSendLightningSats = 100_000u)
        whenever(lightningRepo.canSend(any())).thenReturn(true)
        stubSuccessfulOnchainSend(REGTEST_ADDRESS, 1_000u)
        sut.showSheet(Sheet.Send(SendRoute.Confirm))
        advanceUntilIdle()
        setSendState(
            SendUiState(
                address = REGTEST_ADDRESS,
                amount = 1_000u,
                fixedOnchainAmount = 1_000u,
                decodedInvoice = lightningInvoice("lnbcrt1bothways", amountSats = 1_000u),
                isUnified = true,
                isAmountInputValid = true,
                payMethod = SendMethod.ONCHAIN,
                onchainFeeUi = OnchainFeeUi(sats = 141L),
            ),
        )
    }

    /** Swipes a Max amount of 50,000 sats, then ends a sync whose new maximum the result gives. */
    private suspend fun TestScope.swipeMaxAndSync(): CompletableDeferred<Result<ULong>> {
        whenever(lightningRepo.lightningState).thenReturn(savingsSync)
        sut = createViewModel()
        sut.setIsAuthenticated(true)
        stubSuccessfulOnchainSend(REGTEST_ADDRESS, 55_000u)
        balanceState.value = BalanceState(maxSendOnchainSats = 60_000u)
        val max = CompletableDeferred<Result<ULong>>()
        whenever(lightningRepo.estimateMaxSendOnchain(any(), any(), anyOrNull())).doSuspendableAnswer { max.await() }
        sut.showSheet(Sheet.Send(SendRoute.Confirm))
        advanceUntilIdle()
        setSendState(
            SendUiState(
                address = REGTEST_ADDRESS,
                amount = 50_000u,
                isAmountInputValid = true,
                isMaxAmount = true,
                payMethod = SendMethod.ONCHAIN,
                onchainFeeUi = OnchainFeeUi(sats = 141L),
            ),
        )
        assertTrue(sut.onSendSwipeRelease(sut.sendUiState.value))
        swipeToPay()
        advanceUntilIdle()
        savingsSync.value = savingsSync.value.copy(lastSuccessfulSyncAt = 1L)
        advanceUntilIdle()
        assertEquals(50_000uL, sut.sendUiState.value.amount)
        return max
    }

    private suspend fun verifyOnchainSendAmount(address: String, sats: ULong) = verify(lightningRepo).sendOnChain(
        address = eq(address),
        sats = eq(sats),
        speed = anyOrNull(),
        utxosToSpend = anyOrNull(),
        feeRates = anyOrNull(),
        isTransfer = any(),
        channelId = anyOrNull(),
        isMaxAmount = any(),
        tags = any(),
        beforeSendAttempt = any(),
        onBroadcast = any(),
        requestId = anyOrNull(),
        orderId = anyOrNull(),
        transferContext = anyOrNull(),
        payerIdentity = anyOrNull(),
        paymentDeadlineAt = anyOrNull(),
        contactPublicKey = anyOrNull(),
        approvedMiningFeeSats = anyOrNull(),
        reviewHigherFee = anyOrNull(),
        recheckBeforeSubmission = any(),
        onPrepared = any(),
        paykitAttemptId = anyOrNull(),
    )

    @Test
    fun `a swipe released while the fee is estimated again is refused`() = test {
        setSendState(
            SendUiState(
                address = "bcrt1qtest",
                amount = 50_000u,
                isAmountInputValid = true,
                payMethod = SendMethod.ONCHAIN,
                onchainFeeUi = OnchainFeeUi(sats = 141L, isLoading = true),
            ),
        )

        assertFalse(sut.onSendSwipeRelease(sut.sendUiState.value))
    }

    @Test
    fun `a savings sync ending during a send that pays leaves the paid send alone`() = test {
        val nodeState = MutableStateFlow(LightningState(nodeLifecycleState = NodeLifecycleState.Running))
        whenever(lightningRepo.lightningState).thenReturn(nodeState)
        sut = createViewModel()
        runCurrent()
        whenever(
            lightningRepo.sendOnChain(
                any(), any(), anyOrNull(), anyOrNull(), anyOrNull(), any(), anyOrNull(),
                any(), any(), any(), any(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull(),
                paymentDeadlineAt = anyOrNull(),
                contactPublicKey = anyOrNull(),
                approvedMiningFeeSats = anyOrNull(),
                reviewHigherFee = anyOrNull(),
                recheckBeforeSubmission = any(),
                onPrepared = any(),
                paykitAttemptId = anyOrNull(),
            ),
        ).thenReturn(Result.success(OnchainSendOutcome.Accepted("ab".repeat(32))))
        balanceState.value = BalanceState(maxSendOnchainSats = 100_000u)
        sut.showSheet(Sheet.Send(SendRoute.Confirm))
        runCurrent()
        setSendState(
            SendUiState(
                address = "bcrt1qtest",
                amount = 60_000u,
                isAmountInputValid = true,
                payMethod = SendMethod.ONCHAIN,
                selectedUtxos = persistentListOf(mock<SpendableUtxo>()),
                onchainFeeUi = OnchainFeeUi(sats = 141L),
            ),
        )
        sut.onSendApprovalChange(true)
        nodeState.value = LightningState(nodeLifecycleState = NodeLifecycleState.Running, lastSuccessfulSyncAt = 1L)
        runCurrent()

        sut.setSendEvent(SendEvent.PayConfirmed)
        advanceUntilIdle()
        // What is left after the payment no longer covers the amount paid
        balanceState.value = BalanceState(maxSendOnchainSats = 39_000u)
        clearInvocations(lightningRepo)
        sut.onSendApprovalChange(false)
        advanceUntilIdle()

        verify(lightningRepo, never()).estimateMaxSendOnchain(any(), any(), anyOrNull())
        verify(lightningRepo, never()).determineUtxosToSpend(any(), any())
    }

    @Test
    fun `the first savings sync reselects coins while the send is still opening over another sheet`() = test {
        val nodeState = MutableStateFlow(LightningState(nodeLifecycleState = NodeLifecycleState.Running))
        whenever(lightningRepo.lightningState).thenReturn(nodeState)
        sut = createViewModel()
        runCurrent()
        val syncedUtxos = persistentListOf(mock<SpendableUtxo>())
        whenever(lightningRepo.determineUtxosToSpend(any(), any())).thenReturn(syncedUtxos)
        balanceState.value = BalanceState(maxSendOnchainSats = 100_000u)
        sut.showSheet(Sheet.Hardware())
        runCurrent()
        setSendState(
            SendUiState(
                address = "bcrt1qtest",
                amount = 10_000u,
                payMethod = SendMethod.ONCHAIN,
                selectedUtxos = persistentListOf(mock<SpendableUtxo>()),
            ),
        )
        sut.showSheet(Sheet.Send(SendRoute.Confirm))
        runCurrent()
        assertNull(sut.currentSheet.value)

        nodeState.value = LightningState(nodeLifecycleState = NodeLifecycleState.Running, lastSuccessfulSyncAt = 1L)
        advanceUntilIdle()

        assertEquals(Sheet.Send(SendRoute.Confirm), sut.currentSheet.value)
        assertEquals(syncedUtxos, sut.sendUiState.value.selectedUtxos)
    }

    @Test
    fun `a withdrawal failing after its send closed shows an error toast`() = test {
        val withdraw = LnurlWithdrawData(
            uri = "lnurl",
            callback = "https://lnurl.test/withdraw",
            k1 = "k1-closed",
            defaultDescription = "withdraw",
            minWithdrawable = 1_000_000u,
            maxWithdrawable = 1_000_000u,
            tag = "withdraw",
        )
        val result = CompletableDeferred<Result<LnurlWithdrawResponse>>()
        whenever(lightningRepo.createInvoiceMsats(any(), any(), any())).thenReturn(Result.success("lnbcrt1withdraw"))
        whenever(lightningRepo.requestLnurlWithdraw(any(), any(), any())).doSuspendableAnswer { result.await() }
        sut.showSheet(Sheet.Send(SendRoute.WithdrawConfirm))
        runCurrent()
        setSendState(SendUiState(payMethod = SendMethod.LIGHTNING, lnurl = LnurlParams.LnurlWithdraw(withdraw)))
        sut.onWithdrawConfirmVisit("confirm")
        clearInvocations(toastManager)

        sut.sendEffect.test {
            sut.onConfirmWithdraw()
            runCurrent()
            sut.hideSheet()
            runCurrent()
            result.complete(Result.failure(Exception()))
            runCurrent()
            expectNoEvents()
        }

        assertNull(sut.currentSheet.value)
        verify(toastManager).enqueue(check { assertEquals(Toast.ToastType.ERROR, it.type) })
    }

    @Test
    fun `a withdrawal succeeding while the next recipient is being typed keeps the send open`() = test {
        val withdraw = LnurlWithdrawData(
            uri = "lnurl",
            callback = "https://lnurl.test/withdraw",
            k1 = "k1-next-typed",
            defaultDescription = "withdraw",
            minWithdrawable = 1_000_000u,
            maxWithdrawable = 1_000_000u,
            tag = "withdraw",
        )
        val result = CompletableDeferred<Result<LnurlWithdrawResponse>>()
        whenever(lightningRepo.createInvoiceMsats(any(), any(), any())).thenReturn(Result.success("lnbcrt1withdraw"))
        whenever(lightningRepo.requestLnurlWithdraw(any(), any(), any())).doSuspendableAnswer { result.await() }
        sut.showSheet(Sheet.Send(SendRoute.WithdrawConfirm))
        runCurrent()
        setSendState(SendUiState(payMethod = SendMethod.LIGHTNING, lnurl = LnurlParams.LnurlWithdraw(withdraw)))
        sut.onWithdrawConfirmVisit("confirm")
        clearInvocations(toastManager)

        sut.onConfirmWithdraw()
        runCurrent()
        // Back to Recipient, then Enter Manually
        sut.onWithdrawConfirmVisit(null)
        sut.onRecipientStepShown(true)
        result.complete(Result.success(LnurlWithdrawResponse(status = "OK")))
        runCurrent()

        assertEquals(Sheet.Send(SendRoute.WithdrawConfirm), sut.currentSheet.value)
        verify(toastManager).enqueue(check { assertEquals(Toast.ToastType.SUCCESS, it.type) })
    }

    private suspend fun TestScope.reviewAndGetLink(amountSats: ULong = 1_000u): String {
        val link = stubOnchainAmountScan(amountSats = 30_000u)
        sut.showSheet(Sheet.Send(SendRoute.Confirm))
        advanceUntilIdle()
        setSendState(
            SendUiState(
                address = "bcrt1qreviewed",
                amount = amountSats,
                isAmountInputValid = true,
                payMethod = SendMethod.ONCHAIN,
                onchainFeeUi = OnchainFeeUi(sats = 100L),
            )
        )
        return link
    }

    private fun TestScope.openLink(link: String) {
        sut.onScanResult(link)
        advanceUntilIdle()
        assertEquals(REGTEST_ADDRESS to 30_000uL, sut.sendUiState.value.let { it.address to it.amount })
    }

    @Test
    fun `a link opened during the checks of a swipe is neither confirmed nor warned about by them`() = test {
        // The second one is more than half of the amount swiped, which would ask.
        for (feeSats in listOf(100uL, 900uL)) {
            val fee = CompletableDeferred<Result<ULong>>()
            whenever {
                lightningRepo.calculateTotalFee(any(), anyOrNull(), any(), anyOrNull(), anyOrNull(), any())
            }.doSuspendableAnswer { fee.await() }
            val link = reviewAndGetLink()
            swipeToPay()
            advanceUntilIdle()
            openLink(link)

            fee.complete(Result.success(feeSats))
            advanceUntilIdle()

            assertFalse(sut.sendUiState.value.shouldConfirmPay, "Fee: $feeSats")
            assertNull(sut.sendUiState.value.showSanityWarningDialog, "Fee: $feeSats")
        }
    }

    @Test
    fun `a swipe pays only the send it was made on`() = test {
        val link = reviewAndGetLink()
        val earlier = sut.sendUiState.value
        assertTrue(sut.onSendSwipeRelease(earlier))
        openLink(link)
        assertTrue(sut.onSendSwipeRelease(sut.sendUiState.value))

        sut.setSendEvent(SendEvent.SwipeToPay(earlier.session))
        advanceUntilIdle()
        assertFalse(sut.sendUiState.value.shouldConfirmPay)

        swipeToPay()
        advanceUntilIdle()
        assertTrue(sut.sendUiState.value.shouldConfirmPay)
    }

    @Test
    fun `a swipe is refused once another send has begun`() = test {
        reviewAndGetLink()
        val shown = sut.sendUiState.value
        sendSessionField().setLong(sut, shown.session + 1)

        assertFalse(sut.onSendSwipeRelease(shown))
    }

    @Test
    fun `a link opened while a swipe asks about its amount is not confirmed by that answer`() = test {
        val link = reviewAndGetLink(amountSats = 60_000u)
        swipeToPay()
        advanceUntilIdle()
        assertEquals(SanityWarning.OVER_HALF_BALANCE, sut.sendUiState.value.showSanityWarningDialog)
        openLink(link)

        sut.setSendEvent(SendEvent.ConfirmAmountWarning(SanityWarning.OVER_HALF_BALANCE))
        advanceUntilIdle()

        assertFalse(sut.sendUiState.value.shouldConfirmPay)
        assertEquals(emptyList(), sut.sendUiState.value.confirmedWarnings)
    }

    @Test
    fun `a link opened while a swipe asks for the PIN is paid only by a swipe of its own`() = test {
        stubSuccessfulOnchainSend(REGTEST_ADDRESS, 30_000u)
        val link = reviewAndGetLink()
        swipeToPay()
        advanceUntilIdle()
        assertTrue(sut.sendUiState.value.shouldConfirmPay)
        sut.setSendEvent(SendEvent.ClearPayConfirmation)
        openLink(link)

        sut.sendEffect.test {
            sut.setSendEvent(SendEvent.PayConfirmed)
            advanceUntilIdle()
            assertEquals(SendEffect.ReviewAgain, expectMostRecentItem())
        }
        verifyOnchainSendCount(0)

        confirmCurrentPayment()
        verifyOnchainSendCount(1)
    }

    @Test
    fun `a swipe whose warning or PIN was cancelled confirms nothing`() = test {
        sut.setIsAuthenticated(true)
        stubSuccessfulOnchainSend("bcrt1qreviewed", 60_000u)
        reviewAndGetLink(amountSats = 60_000u)
        swipeToPay()
        advanceUntilIdle()
        assertEquals(SanityWarning.OVER_HALF_BALANCE, sut.sendUiState.value.showSanityWarningDialog)

        sut.sendEffect.test {
            sut.setSendEvent(SendEvent.DismissAmountWarning)
            sut.setSendEvent(SendEvent.PayConfirmed)
            advanceUntilIdle()
            assertEquals(SendEffect.ReviewAgain, expectMostRecentItem())

            swipeToPay()
            advanceUntilIdle()
            assertEquals(SanityWarning.OVER_HALF_BALANCE, sut.sendUiState.value.showSanityWarningDialog)
            sut.setSendEvent(SendEvent.ConfirmAmountWarning(SanityWarning.OVER_HALF_BALANCE))
            advanceUntilIdle()
            assertTrue(sut.sendUiState.value.shouldConfirmPay)
            sut.setSendEvent(SendEvent.ClearPayConfirmation)
            sut.setSendEvent(SendEvent.CancelPayConfirmation)
            sut.setSendEvent(SendEvent.PayConfirmed)
            advanceUntilIdle()
            assertEquals(SendEffect.ReviewAgain, expectMostRecentItem())
        }
        verifyOnchainSendCount(0)

        confirmCurrentPayment()
        verifyOnchainSendCount(1)
    }

    @Test
    fun `a swipe on the review of one send is refused for a link opened meanwhile`() = test {
        reviewAndGetLink()
        val shown = sut.sendUiState.value
        val bolt11 = "lnbcrt1afterlink"
        stubLightningScan(bolt11, 2_000u)
        balanceState.value = BalanceState(maxSendLightningSats = 100_000u)
        sut.onScanResult(bolt11)
        advanceUntilIdle()
        assertEquals(bolt11, sut.sendUiState.value.decodedInvoice?.bolt11)

        assertFalse(sut.onSendSwipeRelease(shown))
        assertTrue(sut.onSendSwipeRelease(sut.sendUiState.value))
    }

    @Test
    fun `a swipe while a link is still being decoded is refused and does not confirm it later`() = test {
        val lnurl = "lnurl1afterswipe"
        val lnurlPay = LnurlPayData(
            uri = lnurl,
            callback = "https://example.com/callback",
            minSendable = 2_000_000uL,
            maxSendable = 2_000_000uL,
            metadataStr = "[]",
            commentAllowed = null,
            allowsNostr = false,
            nostrPubkey = null,
        )
        val address = reviewAndGetLink()
        whenever(lightningRepo.canSend(2_000uL)).thenReturn(true)
        val links = mapOf(
            address to Scanner.OnChain(OnChainInvoice(REGTEST_ADDRESS, 30_000uL, null, null, null)),
            lnurl to Scanner.LnurlPay(lnurlPay),
        )
        for ((link, scanned) in links) {
            reviewAndGetLink()
            balanceState.value = BalanceState(maxSendOnchainSats = 100_000u, maxSendLightningSats = 100_000u)
            val decoded = CompletableDeferred<Scanner>()
            whenever { coreService.decode(link) }.doSuspendableAnswer { decoded.await() }
            sut.onScanResult(link)
            advanceUntilIdle()

            assertFalse(sut.onSendSwipeRelease(sut.sendUiState.value), link)
            swipeToPay()
            advanceUntilIdle()
            decoded.complete(scanned)
            advanceUntilIdle()

            assertTrue(sut.sendUiState.value.isAmountInputValid, link)
            assertFalse(sut.sendUiState.value.shouldConfirmPay, link)
        }
    }

    @Test
    fun `a savings payment sent after a link opened is told over the review of the link`() = test {
        val ended = CompletableDeferred<Unit>()
        val link = reviewAndGetLink()
        val sent = Result.success<OnchainSendOutcome>(OnchainSendOutcome.Accepted("txid", amountSats = 1_000uL))
        stubOnchainSend("bcrt1qreviewed", 1_000u, sent, broadcastTxId = "txid", ended = ended)
        confirmCurrentPayment()

        assertEquals(listOf("SendSucceededToast"), toldOverLink(link) { ended.complete(Unit) })

        assertNull(sut.successSendUiState.value.paymentHashOrTxId)
        assertFalse(sut.sendUiState.value.shouldConfirmPay)
    }

    @Test
    fun `a savings payment not settled after a link opened is told over the review of the link`() = test {
        val earlier = OnchainSendAttempt(
            walletId = WalletScope.default,
            attemptId = "earlier-payment",
            requestId = null,
            orderId = null,
            address = "bcrt1qearlier",
            amountSats = 2_000uL,
            isMaxAmount = false,
            feeRateSatsPerVByte = 1uL,
            isTransfer = false,
            channelId = null,
            tags = emptyList(),
            evidence = OnchainSendEvidence.Unknown,
        )
        val endings = listOf<Pair<Result<OnchainSendOutcome>, String>>(
            // Only the payment before it is open, and this one was never sent.
            Result.failure<OnchainSendOutcome>(OnchainSendBlockedError(earlier)) to "SendBlockedToast",
            Result.failure<OnchainSendOutcome>(OnchainSendPendingError(AppError("timeout"))) to "SendPendingToast",
            Result.success<OnchainSendOutcome>(OnchainSendOutcome.Unknown("txid")) to "SendPendingToast",
            Result.success<OnchainSendOutcome>(OnchainSendOutcome.Rejected("txid", "refused")) to "SendPendingToast",
        )
        for ((ending, toast) in endings) {
            val ended = CompletableDeferred<Unit>()
            val link = reviewAndGetLink()
            stubOnchainSend("bcrt1qreviewed", 1_000u, ending, ended = ended)
            confirmCurrentPayment()

            // The newest message takes the place of the others.
            assertEquals(toast, toldOverLink(link) { ended.complete(Unit) }.last(), "$ending")
        }
    }

    @Test
    fun `a savings payment whose Send closed before it ended is told by a message`() = test {
        whenever(context.getString(any())).thenReturn("text")
        val endings = listOf(
            Result.success<OnchainSendOutcome>(OnchainSendOutcome.Accepted("txid")) to "SendSucceededToast",
            Result.success<OnchainSendOutcome>(OnchainSendOutcome.Unknown("txid")) to "SendPendingToast",
            Result.failure<OnchainSendOutcome>(OnchainSendPendingError(AppError("timeout"))) to "SendPendingToast",
        )
        for ((ending, toast) in endings) {
            val ended = CompletableDeferred<Unit>()
            reviewAndGetLink()
            stubOnchainSend("bcrt1qreviewed", 1_000u, ending, ended = ended)
            confirmCurrentPayment()
            val told = toldByToasts()

            sut.hideSheet()
            ended.complete(Unit)
            advanceUntilIdle()

            assertEquals(listOf(toast), told, "$ending")
            assertNull(sut.currentSheet.value, "$ending")
        }
    }

    @Test
    fun `a lightning payment whose Send closed before it ended is told once by a message`() = test {
        whenever(context.getString(any())).thenReturn("text")
        stubSentActivity()
        val paid = Event.PaymentSuccessful("010203", "010203", paymentPreimage = null, feePaidMsat = null)
        val failed = Event.PaymentFailed("010203", "010203", reason = null)
        val endings = listOf<Triple<Result<String>, Event?, String>>(
            Triple(Result.failure(PaymentPendingException("010203")), null, "SendPendingToast"),
            Triple(Result.failure(AppError("No route")), null, "PaymentFailedToast"),
            Triple(Result.success("010203"), failed, "PaymentFailedToast"),
            Triple(Result.success("010203"), paid, "PendingPaymentSucceededToast"),
        )
        for ((answer, event, toast) in endings) {
            val sent = CompletableDeferred<Unit>()
            whenever(pendingPaymentRepo.isPending("010203")).thenReturn(toast == "SendPendingToast")
            reviewAndGetLink()
            whenever { lightningRepo.payInvoice(any(), anyOrNull(), anyOrNull(), any()) }.doSuspendableAnswer {
                sent.await()
                answer
            }
            val invoice = lightningInvoice("lnbcrt1closedsend", 1_000u)
            setSendState(SendUiState(amount = 1_000u, payMethod = SendMethod.LIGHTNING, decodedInvoice = invoice))
            sut.setSendEvent(SendEvent.PayConfirmed)
            advanceUntilIdle()
            val told = toldByToasts()

            sut.hideSheet()
            sent.complete(Unit)
            runCurrent()
            event?.let { emitNodeEvent(it) }
            advanceUntilIdle()

            assertEquals(listOf(toast), told, "$answer $event")
        }
    }

    @Test
    fun `a lightning payment that ends after a link opened is told once over the review of the link`() = test {
        stubSentActivity()
        val paid = Event.PaymentSuccessful("010203", "010203", paymentPreimage = null, feePaidMsat = null)
        val failed = Event.PaymentFailed("010203", "010203", reason = null)
        val endings = listOf<Triple<Result<String>, Event?, String>>(
            Triple(Result.failure(PaymentPendingException("010203")), null, "SendPendingToast"),
            Triple(Result.failure(AppError("No route")), null, "PaymentFailedToast"),
            Triple(Result.success("010203"), failed, "PaymentFailedToast"),
            Triple(Result.success("010203"), paid, "PendingPaymentSucceededToast"),
        )
        for ((answer, event, toast) in endings) {
            val sent = CompletableDeferred<Unit>()
            whenever(pendingPaymentRepo.isPending("010203")).thenReturn(toast == "SendPendingToast")
            val link = reviewAndGetLink()
            whenever { lightningRepo.payInvoice(any(), anyOrNull(), anyOrNull(), any()) }.doSuspendableAnswer {
                sent.await()
                answer
            }
            val invoice = lightningInvoice("lnbcrt1swipedbefore", 1_000u)
            setSendState(SendUiState(amount = 1_000u, payMethod = SendMethod.LIGHTNING, decodedInvoice = invoice))
            sut.setSendEvent(SendEvent.PayConfirmed)
            advanceUntilIdle()

            val told = toldOverLink(link) {
                sent.complete(Unit)
                runCurrent()
                event?.let { emitNodeEvent(it) }
            }

            assertEquals(listOf(toast), told, "$answer $event")
            assertNull(sut.successSendUiState.value.paymentHashOrTxId, "$answer $event")
        }
        verify(pendingPaymentRepo).track("010203")
    }

    @Test
    fun `a lightning payment that settled before it was tracked is told once over the review of a link`() = test {
        stubSentActivity()
        val paid = Event.PaymentSuccessful("010203", "010203", paymentPreimage = null, feePaidMsat = null)
        val failed = Event.PaymentFailed("010203", "010203", reason = null)
        // The payment's own event comes while Send still waits, which leaves a failure to Send, or never comes.
        val endings = listOf(
            Triple(paid, true, "PendingPaymentSucceededToast"),
            Triple(paid, false, "PendingPaymentSucceededToast"),
            Triple(failed, true, "PendingPaymentFailedToast"),
            Triple(failed, false, "PendingPaymentFailedToast"),
        )
        for ((settled, hasEvent, toast) in endings) {
            val pending = usePendingPayments()
            val sent = CompletableDeferred<Unit>()
            val link = reviewAndGetLink()
            whenever { lightningRepo.payInvoice(any(), anyOrNull(), anyOrNull(), any()) }.doSuspendableAnswer {
                sent.await()
                Result.failure(PaymentPendingException("010203"))
            }
            whenever { lightningRepo.settledSparkSendEvent(eq("010203"), any()) }.thenReturn(settled)
            val invoice = lightningInvoice("lnbcrt1swipedbefore", 1_000u)
            setSendState(SendUiState(amount = 1_000u, payMethod = SendMethod.LIGHTNING, decodedInvoice = invoice))
            sut.setSendEvent(SendEvent.PayConfirmed)
            advanceUntilIdle()

            val told = toldOverLink(link) {
                if (hasEvent) emitNodeEvent(settled)
                advanceUntilIdle()
                sent.complete(Unit)
            }

            assertEquals(listOf(toast), told, "$settled $hasEvent")
            assertFalse(pending.isPending("010203"), "$settled $hasEvent")
        }
    }

    /** Opens [link] during a payment and lets it [end]. Returns the messages that told how, over the link's review. */
    private suspend fun TestScope.toldOverLink(link: String, end: suspend () -> Unit): List<String> {
        whenever(context.getString(any())).thenReturn("text")
        openLink(link)
        val told = toldByToasts()
        sut.sendEffect.test {
            end()
            advanceUntilIdle()
            expectNoEvents()
        }
        assertEquals(REGTEST_ADDRESS to 30_000uL, sut.sendUiState.value.let { it.address to it.amount })
        return told
    }

    private suspend fun stubSentActivity(
        found: CompletableDeferred<Unit>? = null,
        satsOf: (hash: String) -> ULong = { 1_000uL },
    ) {
        whenever { activityRepo.findActivityByPaymentId(any(), any(), any(), any()) }.doSuspendableAnswer {
            found?.await()
            val sats = satsOf(it.getArgument(0))
            val row = mock<LightningActivity> { on { value } doReturn sats }
            Result.success(mock<BitkitActivity.Lightning> { on { v1 } doReturn row })
        }
    }

    @Test
    fun `a payment's event opens its success only over the send that can have made it`() = test {
        whenever(context.getString(any())).thenReturn("text")
        stubSentActivity()
        val link = reviewAndGetLink()
        val invoice = lightningInvoice("lnbcrt1onscreen", 1_000u)
        val unused = invoice.copy(paymentHash = byteArrayOf(0x0e))
        val lnurl = LnurlPayData("lnurl", "https://example.com", 1_000uL, 5_000_000uL, "[]", null, false, null)
        val sends = listOf(
            Triple("savings", SendUiState(payMethod = SendMethod.ONCHAIN), "0a"),
            Triple("its invoice", SendUiState(payMethod = SendMethod.ONCHAIN, decodedInvoice = unused), "0e"),
            Triple("invoice", SendUiState(payMethod = SendMethod.LIGHTNING, decodedInvoice = invoice), "0b"),
            Triple("lnurl", SendUiState(payMethod = SendMethod.LIGHTNING, lnurl = LnurlParams.LnurlPay(lnurl)), "0c"),
            Triple("its own", SendUiState(payMethod = SendMethod.LIGHTNING, decodedInvoice = invoice), "010203"),
        )
        for ((name, state, paymentHash) in sends) {
            setSendState(state)
            assertEquals(name == "its own", opensSuccess(paymentHash), name)
        }
        openLink(link)
        assertFalse(opensSuccess("0d"), "link")
    }

    @Test
    fun `a payment's event opens its success over a contact's payment only if that can be the one`() = test {
        whenever(context.getString(any())).thenReturn("text")
        stubSentActivity()
        whenever { payReviewedRequest() }.doSuspendableAnswer { awaitCancellation() }
        val spending = BalanceState(maxSendLightningSats = 100_000u)
        val bolt11 = "lnbcrt1contactpaid"
        stubLightningScan(bolt11, 2_000u)
        val invoice = lightningDestination(bolt11)

        balanceState.value = spending
        openRequest(incomingRequest(), invoice)
        assertFalse(opensSuccess("0a"), "Not paid yet")
        sut.hideSheet()

        assertFalse(opensOverPaidRequest("0b", BalanceState(maxSendOnchainSats = 100_000u), onchainDestination(2_000u)))
        assertFalse(opensOverPaidRequest("0c", spending, invoice), "Another invoice")
        assertTrue(opensOverPaidRequest("010203", spending, invoice), "Its own invoice")

        usdtState.value = UsdtWalletState(balance = 50_000_000u)
        openRequest(incomingRequest(PaykitUsdtProfile.amount(5_000_000u)), usdtDestination(5_000_000u))
        val review = launch { sut.sendPaykitUsdt(usdtQuote(amount = 5_000_000u, maximumFee = 20u)) }
        advanceUntilIdle()
        assertFalse(opensSuccess("0d"), "USDT")
        review.cancelAndJoin()
    }

    /** Whether the success of [paymentHash] opens over a request that is being paid from [balance] at [destination]. */
    private suspend fun TestScope.opensOverPaidRequest(
        paymentHash: String,
        balance: BalanceState,
        destination: PaykitDestination,
    ): Boolean {
        balanceState.value = balance
        openRequest(incomingRequest(), destination)
        confirmCurrentPayment()
        verifyBlocking(paykitRequests) { payReviewedRequest() }
        clearInvocations(paykitRequests)
        return opensSuccess(paymentHash).also { sut.hideSheet() }
    }

    @Test
    fun `a QuickPay that ends as the next send opens, shows or pays leaves the review of a link as it is`() = test {
        endBesideNextSend(first = TestSend(isLink = false, isQuickPay = true), next = TestSend(isLink = true))
    }

    @Test
    fun `a QuickPay that ends as the next send opens, shows or pays leaves the QuickPay of a link as it is`() = test {
        for (isLink in listOf(false, true)) {
            endBesideNextSend(first = TestSend(isLink, isQuickPay = true), next = TestSend(true, isQuickPay = true))
        }
    }

    @Test
    fun `an invoice whose payment ends as the next send opens, shows or pays leaves that one as it is`() = test {
        endBesideNextSend(first = TestSend(isLink = false), next = TestSend(isLink = true))
        endBesideNextSend(first = TestSend(isLink = false), next = TestSend(isLink = true, isQuickPay = true))
    }

    @Test
    fun `a link whose payment ends as the next send opens, shows or pays leaves the review of an invoice as it is`() =
        test { endBesideNextSend(first = TestSend(isLink = true), next = TestSend(isLink = false)) }

    @Test
    fun `a QuickPay that fails while the review of a link shows is told once by a message`() = test {
        val told = stubPaymentMessages()
        openLightningSend(TestSend(isLink = false, isQuickPay = true), hash = "01", sats = 1_000u)
        val quickPayId = assertNotNull(sut.quickPayData.value).id
        openLightningSend(TestSend(isLink = true), hash = "02", sats = 2_000u)
        val shown = sut.sendUiState.value
        val failure = QuickPayPaymentFailedError("01", PaymentFailureReason.ROUTE_NOT_FOUND, paymentRequest = null)

        for ((index, isScreenAttached) in listOf(true, false).withIndex()) {
            whenever { quickPayRepo.signalCompletion(anyOrNull(), anyOrNull(), any(), anyOrNull(), anyOrNull()) }
                .thenReturn(
                    QuickPayCompletionOutcome(
                        kind = QuickPayCompletionKind.SETTLED_FAILURE,
                        invoicePaymentHash = "01",
                        sessionNotified = isScreenAttached,
                        requestId = quickPayId,
                    ),
                )
            sut.sendEffect.test {
                emitNodeEvent(Event.PaymentFailed("01", "01", PaymentFailureReason.ROUTE_NOT_FOUND))
                // The screen that was told goes away without showing it, which hands the failure over
                if (isScreenAttached) quickPayUnhandledFailures.emit(failure)
                advanceUntilIdle()
                expectNoEvents()
            }
            assertEquals(List(index + 1) { "PaymentFailedToast" }, told)
            assertEquals(shown, sut.sendUiState.value)
        }
    }

    @Test
    fun `a link opened while a payment's success gets ready keeps its review`() = test {
        val told = stubPaymentMessages()
        openLightningSend(TestSend(isLink = false), hash = "01", sats = 1_000u)
        val opened = CompletableDeferred<Unit>()
        whenever { paykitRequests.lightningAmountSats("01") }.doSuspendableAnswer {
            opened.await()
            null
        }

        emitNodeEvent(Event.PaymentSuccessful("01", "01", paymentPreimage = null, feePaidMsat = null))
        runCurrent()
        openLightningSend(TestSend(isLink = true), hash = "02", sats = 2_000u)
        val shown = sut.sendUiState.value
        sut.sendEffect.test {
            opened.complete(Unit)
            advanceUntilIdle()
            expectNoEvents()
        }

        assertEquals(shown, sut.sendUiState.value)
        assertEquals(listOf<String?>("PendingPaymentSucceededToast"), told)
        assertNull(sut.successSendUiState.value.paymentHashOrTxId)
    }

    @Test
    fun `payments that end in the same way once their Sends closed are each told`() = test {
        whenever(context.getString(any())).thenReturn("text")
        val refused = PaykitPayment(PaykitPayResult.Refused("dispatch_unavailable"), null)
        val tooLow = PaykitRailNotSent("too low", PaykitPaymentFailure.BELOW_MINIMUM, minimumSats = 5_000u)
        whenever { formatMoneyValue(any()) }.thenReturn("5 000")
        balanceState.value = BalanceState(maxSendOnchainSats = 100_000u)
        val told = mutableListOf<Toast>()
        val shown = mutableListOf<Toast>()
        val queue = ToastQueueManager(backgroundScope)
        backgroundScope.launch { queue.currentToast.filterNotNull().collect { shown += it } }
        whenever(toastManager.enqueue(any())).thenAnswer {
            val toast = it.getArgument<Toast>(0)
            told += toast
            queue.enqueue(toast)
        }
        suspend fun closeSend(ending: Result<PaykitPayment>): () -> Unit {
            openContact(private = { listOf(onchainDestination(1u)) })
            enterContactAmount(5_000u)
            val answered = CompletableDeferred<Unit>()
            whenever { payReviewedContact() }.doSuspendableAnswer {
                answered.await()
                ending.getOrThrow()
            }
            confirmCurrentPayment()
            sut.hideSheet()
            return { answered.complete(Unit) }
        }
        fun closeSent(type: NewTransactionSheetType, index: Int): () -> Unit =
            { sut.onSendSuccess(sent(type, index), isReplaced = true) }
        val ways = mapOf<String, suspend (index: Int) -> () -> Unit>(
            "Lightning" to { closeSent(NewTransactionSheetType.LIGHTNING, it) },
            "On-chain" to { closeSent(NewTransactionSheetType.ONCHAIN, it) },
            "Refused" to { closeSend(Result.success(refused)) },
            "Not sent" to { closeSend(Result.failure(tooLow)) },
        )
        for ((way, close) in ways) {
            val ends = List(2) { close(it) }
            advanceUntilIdle()
            told.clear()
            shown.clear()

            for (end in ends) end()
            advanceTimeBy(10.seconds)

            assertEquals(2, told.size, "$way: $told")
            assertEquals(told, shown, way)
            assertEquals(1, told.distinctBy { it.description to it.testTag }.size, "$way: $told")
        }
    }

    private fun sent(type: NewTransactionSheetType, index: Int) = NewTransactionSheetDetails(
        type = type,
        direction = NewTransactionSheetDirection.SENT,
        paymentHashOrTxId = "$type $index",
        sats = 1_000L,
    )

    @Test
    fun `a payment by Send of an invoice that Paykit failed to pay before is told once it fails too`() = test {
        val pending = usePendingPayments()
        val told = stubPaymentMessages()
        whenever { paykitRequests.isAttempted(any(), eq(false)) }.thenReturn(true)
        whenever { lightningRepo.payInvoice(any(), anyOrNull(), anyOrNull(), any()) }.thenReturn(Result.success("01"))
        balanceState.value = BalanceState(maxSendLightningSats = 100_000u)
        openLightningSend(TestSend(isLink = false), hash = "01", sats = 1_000u)
        confirmCurrentPayment(settle = { advanceTimeBy(1.seconds) })
        sut.hideSheet()
        runCurrent()
        val toldBefore = told.size

        emitNodeEvent(failed("01"))
        advanceUntilIdle()
        assertEquals(listOf<String?>("PaymentFailedToast"), told.drop(toldBefore))

        assertEquals(listOf("FAILED"), failedByPaykit("01", pending), "Paykit's next try is told by its outcome")
        assertEquals(listOf<String?>("PaymentFailedToast"), told.drop(toldBefore))
    }

    @Test
    fun `a payment by Paykit of an invoice that Send couldn't send before is told once it fails`() = test {
        val pending = usePendingPayments()
        val told = stubPaymentMessages()
        whenever { paykitRequests.isAttempted(any(), eq(false)) }.thenReturn(true)
        whenever { lightningRepo.payInvoice(any(), anyOrNull(), anyOrNull(), any()) }
            .thenReturn(Result.failure(AppError("not sent")))
        balanceState.value = BalanceState(maxSendLightningSats = 100_000u)
        openLightningSend(TestSend(isLink = false), hash = "01", sats = 1_000u)
        confirmCurrentPayment()
        sut.hideSheet()
        advanceUntilIdle()
        val toldBefore = told.size

        assertEquals(listOf("FAILED"), failedByPaykit("01", pending))

        assertEquals(emptyList(), told.drop(toldBefore))
    }

    @Test
    fun `a payment by Paykit of an invoice that Send paid before is told once it fails`() = test {
        val sent = Result.success("01")
        val ways = mapOf(
            "its event" to (sent to null),
            "the history" to (sent to succeeded("01")),
            "the history, once pending" to (Result.failure<String>(PaymentPendingException("01")) to succeeded("01")),
        )
        for ((way, answers) in ways) {
            val (result, settled) = answers
            val pending = usePendingPayments()
            val told = stubPaymentMessages()
            whenever { paykitRequests.isAttempted(any(), eq(false)) }.thenReturn(true)
            whenever { lightningRepo.payInvoice(any(), anyOrNull(), anyOrNull(), any()) }.thenReturn(result)
            whenever { lightningRepo.settledSparkSendEvent(any(), any()) }.thenReturn(settled)
            balanceState.value = BalanceState(maxSendLightningSats = 100_000u)
            openLightningSend(TestSend(isLink = false), hash = "01", sats = 1_000u)
            confirmCurrentPayment(settle = { advanceTimeBy(1.seconds) })
            if (settled == null) emitNodeEvent(succeeded("01"))
            advanceUntilIdle()
            sut.hideSheet()
            advanceUntilIdle()
            whenever { lightningRepo.settledSparkSendEvent(any(), any()) }.thenReturn(null)
            val toldBefore = told.size

            assertEquals(listOf("FAILED"), failedByPaykit("01", pending), way)

            assertEquals(emptyList(), told.drop(toldBefore), way)
        }
    }

    /** Paykit pays the invoice of [hash], and fails once Send closed. Returns what its outcome tells. */
    private suspend fun TestScope.failedByPaykit(hash: String, pending: PendingPaymentRepo): List<String> {
        val told = mutableListOf<String>()
        val answer = payContactBy(ContactWay.INVOICE, hash)
        val attempt = ContactWay.INVOICE.stubAttempt(hash)
        sut.hideSheet()
        emitNodeEvent(failed(hash))
        val outcome = PaymentOutcome.Failed("attempt", "no route")
        outcomeEffects(pending, told).apply(outcome, payment = null, attempt = attempt)
        answer.complete(PaykitPayment(PaykitPayResult.Outcome(outcome), attempt))
        advanceUntilIdle()
        return told
    }

    @Test
    fun `a QuickPay that fails while its screen is built anew is told by that screen only`() = test {
        val told = stubPaymentMessages()
        openLightningSend(TestSend(isLink = false, isQuickPay = true), hash = "01", sats = 1_000u)
        val requestId = assertNotNull(sut.quickPayData.value).id
        // The invoice of an LNURL, which Send doesn't know.
        val failed = QuickPayCompletionOutcome(
            kind = QuickPayCompletionKind.SETTLED_FAILURE,
            invoicePaymentHash = "03",
            requestId = requestId,
        )
        whenever { quickPayRepo.signalCompletion(anyOrNull(), anyOrNull(), any(), anyOrNull(), anyOrNull()) }
            .thenReturn(failed)
        for (isOpen in listOf(true, false)) {
            if (!isOpen) sut.hideSheet()

            emitNodeEvent(Event.PaymentFailed("03", "03", PaymentFailureReason.ROUTE_NOT_FOUND))
            advanceUntilIdle()

            assertEquals(if (isOpen) emptyList() else listOf("PaymentFailedToast"), told, "Open: $isOpen")
        }
    }

    /** A Lightning send, of an invoice or of a link with a fixed amount. */
    private data class TestSend(val isLink: Boolean, val isQuickPay: Boolean = false)

    private enum class NextSend { OPENS, SHOWS, PAYS }

    /** The payment hash of the next [TestSend], of two digits. */
    private var testSendHash = 10

    /**
     * Pays [first] and lets it succeed while [next] opens, while it shows and while it pays. A message tells the first
     * one, once, and the next one stays as it is and shows its own success.
     */
    private suspend fun TestScope.endBesideNextSend(first: TestSend, next: TestSend) {
        val told = stubPaymentMessages()
        val paid = mutableMapOf<String, CompletableDeferred<Unit>>()
        val quickPayIds = mutableMapOf<String, String>()
        balanceState.value = BalanceState(maxSendLightningSats = 100_000u)
        whenever { lightningRepo.payInvoice(any(), anyOrNull(), anyOrNull(), any()) }.doSuspendableAnswer {
            val hash = it.getArgument<String>(0).removePrefix(TEST_SEND_BOLT11)
            paid.getOrPut(hash) { CompletableDeferred() }.await()
            Result.success(hash)
        }
        whenever { quickPayRepo.signalCompletion(anyOrNull(), anyOrNull(), any(), anyOrNull(), anyOrNull()) }
            .doSuspendableAnswer {
                quickPayIds[it.getArgument<String>(1)]?.let(::quickPaySuccess) ?: QuickPayCompletionOutcome.None
            }
        suspend fun succeed(hash: String) {
            paid[hash]?.complete(Unit)
            runCurrent()
            emitNodeEvent(Event.PaymentSuccessful(hash, hash, paymentPreimage = null, feePaidMsat = null))
            advanceUntilIdle()
        }

        for (point in NextSend.entries) {
            val name = "$first $next $point"
            val firstHash = "${testSendHash++}"
            val nextHash = "${testSendHash++}"
            val toldBefore = told.size
            suspend fun succeedFirst() = sut.sendEffect.test {
                val shown = sut.sendUiState.value
                succeed(firstHash)
                expectNoEvents()
                assertEquals(shown, sut.sendUiState.value, name)
                assertEquals(listOf<String?>("PendingPaymentSucceededToast"), told.drop(toldBefore), name)
            }
            sut.showSheet(Sheet.Send())
            advanceUntilIdle()
            openLightningSend(first, firstHash, sats = 1_000u)
            sut.quickPayData.value?.let { quickPayIds[firstHash] = it.id }
            assertEquals(first.isQuickPay, firstHash in quickPayIds, name)
            if (!first.isQuickPay) confirmCurrentPayment()

            val opened = CompletableDeferred<Unit>()
            openLightningSend(next, nextHash, sats = 2_000u, opened)
            assertEquals(0uL, sut.sendUiState.value.amount, name)
            if (point == NextSend.OPENS) succeedFirst()
            opened.complete(Unit)
            advanceUntilIdle()
            assertEquals(2_000uL to next.isLink, sut.sendUiState.value.run { amount to (lnurl != null) }, name)
            sut.quickPayData.value?.let { quickPayIds[nextHash] = it.id }
            assertEquals(next.isQuickPay, nextHash in quickPayIds, name)

            if (point == NextSend.SHOWS) succeedFirst()
            if (!next.isQuickPay) confirmCurrentPayment()
            if (point == NextSend.PAYS) succeedFirst()

            sut.sendEffect.test {
                succeed(nextHash)
                assertEquals(SendEffect.PaymentSuccess, awaitItem(), name)
                expectNoEvents()
            }
            assertEquals(nextHash, sut.successSendUiState.value.paymentHashOrTxId, name)
            assertEquals(toldBefore + 1, told.size, name)
            sut.hideSheet()
            advanceUntilIdle()
        }
    }

    /** Opens [send] of [sats] by its scan, whose payment has [hash], and holds it back until it is [opened]. */
    private suspend fun TestScope.openLightningSend(
        send: TestSend,
        hash: String,
        sats: ULong,
        opened: CompletableDeferred<Unit>? = null,
    ) {
        val invoice = lightningInvoice("$TEST_SEND_BOLT11$hash", sats).copy(paymentHash = hash.fromHex())
        val msats = sats * 1_000u
        val link = LnurlPayData("lnurl1$hash", "https://example.com", msats, msats, "[]", null, false, null)
        enableQuickPay(canApply = send.isQuickPay)
        val input = if (send.isLink) link.uri else invoice.bolt11
        whenever { coreService.decode(input) }.doSuspendableAnswer {
            opened?.await()
            if (send.isLink) Scanner.LnurlPay(link) else Scanner.Lightning(invoice)
        }
        whenever { lightningRepo.fetchLnurlInvoice(eq(link), any(), anyOrNull()) }.thenReturn(Result.success(invoice))
        whenever(lightningRepo.canSend(any())).thenReturn(true)
        sut.onScanResult(input)
        advanceUntilIdle()
    }

    private fun quickPaySuccess(requestId: String?) = QuickPayCompletionOutcome(
        kind = QuickPayCompletionKind.SETTLED_SUCCESS,
        sessionNotified = true,
        requestId = requestId,
    )

    /** Every sent payment has an activity. The test tags of the messages shown from now on. */
    private suspend fun stubPaymentMessages(): List<String> {
        whenever(context.getString(any())).thenReturn("text")
        stubSentActivity()
        return toldByToasts()
    }

    /** How a contact is paid over Lightning. Only an invoice tells Send its payment hash. */
    private enum class ContactWay { INVOICE, LNURL, SWAP }

    /** What Paykit knows of the payment of [hash], which goes out in this way. */
    private fun ContactWay.stubAttempt(hash: String?): PaykitMethodAttempt {
        val attempt = when (this) {
            ContactWay.INVOICE, ContactWay.LNURL ->
                paykitAttempt(PaykitMethodAttempt.Rail.LIGHTNING, paymentHash = hash)
            ContactWay.SWAP -> paykitAttempt(PaykitMethodAttempt.Rail.ONCHAIN)
        }
        val swap = PaykitRailOnchainSend(PaykitRailOnchainSend.Route.SWAP, REGTEST_ADDRESS, 2_000u, 0L, holdHash = hash)
        whenever(paykitRails.onchainRecord("attempt")).thenReturn(swap.takeIf { this == ContactWay.SWAP })
        whenever { paykitRequests.attempt("attempt") }.thenReturn(attempt)
        return attempt
    }

    /** Swipes for a contact's request paid as [hash] in this [way], which waits for the returned answer of Paykit. */
    private suspend fun TestScope.payContactBy(way: ContactWay, hash: String): CompletableDeferred<PaykitPayment> {
        val invoice = lightningInvoice("lnbcrt1contactway$hash", 2_000u).copy(paymentHash = hash.fromHex())
        whenever(coreService.decode(invoice.bolt11)).thenReturn(Scanner.Lightning(invoice))
        val lnurl = "lnurl1contactway"
        val pay = LnurlPayData(lnurl, "https://example.com", 1_000uL, 9_000_000uL, "[]", null, false, null)
        whenever(coreService.decode(lnurl)).thenReturn(Scanner.LnurlPay(pay))
        whenever(lightningRepo.canSend(any())).thenReturn(true)
        whenever { paykitRails.spendingOnchainQuote(any(), any(), any(), any()) }
            .thenReturn(PaykitSpendingQuote.Fee(300u, swapProvider = "Provider"))
        way.stubAttempt(hash = null)
        val answer = CompletableDeferred<PaykitPayment>()
        whenever { payReviewedRequest() }.doSuspendableAnswer {
            it.getArgument<PaykitPaymentScreen>(3).onBegan("attempt")
            answer.await()
        }
        balanceState.value = BalanceState(maxSendLightningSats = 100_000u)
        openRequest(
            incomingRequest(),
            when (way) {
                ContactWay.INVOICE -> lightningDestination(invoice.bolt11)
                ContactWay.LNURL ->
                    paykitDestination(PaykitBitcoin.LIGHTNING_LNURL, lnurl, PaykitBitcoin.amount(2_000u))
                ContactWay.SWAP -> onchainDestination(2_000u)
            },
        )
        confirmCurrentPayment()
        verifyBlocking(paykitRequests) { payReviewedRequest() }
        clearInvocations(paykitRequests)
        return answer
    }

    /** Opens QuickPays that stay under way, the last of which Send shows. Returns their payment hashes. */
    private suspend fun TestScope.openQuickPays(count: Int): List<String> = List(count) {
        val hash = "${testSendHash++}"
        openLightningSend(TestSend(isLink = false, isQuickPay = true), hash, sats = 1_000u)
        val id = assertNotNull(sut.quickPayData.value).id
        val failure = QuickPayCompletionOutcome(
            kind = QuickPayCompletionKind.SETTLED_FAILURE,
            invoicePaymentHash = hash,
            requestId = id,
        )
        for ((isPaid, outcome) in mapOf(true to quickPaySuccess(id), false to failure)) {
            whenever { quickPayRepo.signalCompletion(any(), eq(hash), eq(isPaid), anyOrNull(), anyOrNull()) }
                .thenReturn(outcome)
        }
        hash
    }

    private fun succeeded(hash: String) =
        Event.PaymentSuccessful(hash, hash, paymentPreimage = null, feePaidMsat = null)

    private fun failed(hash: String?) = Event.PaymentFailed(hash, hash, reason = null)

    /**
     * The [events], which come right after each other, add one message each to those [told] and nothing to the
     * [effects], and Send stays as it is.
     */
    private suspend fun TestScope.assertOnlyTold(
        told: List<String>,
        effects: List<SendEffect>,
        name: String,
        vararg events: Event,
    ) {
        val toldBefore = told.size
        val shown = sut.sendUiState.value
        for (event in events) emitNodeEvent(event)
        advanceUntilIdle()
        val messages = events.map {
            if (it is Event.PaymentFailed) "PaymentFailedToast" else "PendingPaymentSucceededToast"
        }
        val message = "$name: ${events.toList()}"
        assertEquals(messages, told.drop(toldBefore), message)
        assertEquals(emptyList(), effects, message)
        assertEquals(shown, sut.sendUiState.value, message)
    }

    @Test
    fun `another payment that ends leaves a contact's one as it is until its own end`() = test {
        val told = stubPaymentMessages()
        var ownHash = ""
        stubSentActivity { if (it == ownHash) 2_000uL else 1_000uL }
        val effects = mutableListOf<SendEffect>()
        val collected = launch { sut.sendEffect.collect { effects += it } }
        for (way in ContactWay.entries) {
            for (isEventFirst in listOf(true, false)) {
                val name = "$way $isEventFirst"
                ownHash = "${testSendHash++}"
                val others = List(4) { "${testSendHash++}" }
                val quickPays = openQuickPays(count = 5)
                val answer = payContactBy(way, ownHash)
                effects.clear()

                // Before the contact's payment goes out, while its hash can still be unknown, and once it did.
                assertOnlyTold(told, effects, name, succeeded(quickPays[4]))
                assertOnlyTold(told, effects, name, failed(quickPays[3]))
                assertOnlyTold(told, effects, name, succeeded(others[0]), failed(others[1]))
                val attempt = way.stubAttempt(ownHash)
                assertOnlyTold(told, effects, name, succeeded(quickPays[2]))
                assertOnlyTold(told, effects, name, failed(quickPays[1]))
                assertOnlyTold(told, effects, name, succeeded(others[2]), failed(others[3]), failed(hash = null))

                suspend fun reportSuccess() = emitNodeEvent(succeeded(ownHash))
                var toldBefore = told.size
                if (isEventFirst) reportSuccess() else answer.complete(PaykitPayment(PAID, attempt))
                advanceUntilIdle()
                assertEquals(listOf<SendEffect>(SendEffect.PaymentSuccess), effects, name)
                assertEquals(emptyList(), told.drop(toldBefore), name)
                val success = sut.successSendUiState.value
                assertEquals(ownHash to 2_000L, success.run { paymentHashOrTxId to sats }, name)

                effects.clear()
                assertOnlyTold(told, effects, name, succeeded(quickPays[0]))
                assertEquals(success, sut.successSendUiState.value, name)

                toldBefore = told.size
                if (isEventFirst) answer.complete(PaykitPayment(PAID, attempt)) else reportSuccess()
                advanceUntilIdle()
                assertEquals(emptyList(), effects, name)
                assertEquals(emptyList(), told.drop(toldBefore), name)
                assertEquals(success, sut.successSendUiState.value, name)
                sut.hideSheet()
                advanceUntilIdle()
            }
        }
        collected.cancel()
    }

    @Test
    fun `a contact's payment that fails shows its error alone`() = test {
        val told = stubPaymentMessages()
        val refusal = PaykitPayResult.Outcome(PaymentOutcome.Failed("attempt", "message"))
        val expected = mutableListOf<String>()
        val effects = mutableListOf<SendEffect>()
        val collected = launch { sut.sendEffect.collect { effects += it } }
        for (way in ContactWay.entries) {
            for (isEventFirst in listOf(true, false)) {
                val name = "$way $isEventFirst"
                val hash = "${testSendHash++}"
                val quickPays = openQuickPays(count = 5)
                val answer = payContactBy(way, hash)
                effects.clear()

                assertOnlyTold(told, effects, name, succeeded(quickPays[4]))
                assertOnlyTold(told, effects, name, failed(quickPays[3]))
                val attempt = way.stubAttempt(hash).copy(state = PaykitMethodAttempt.State.FAILED)
                assertOnlyTold(told, effects, name, succeeded(quickPays[2]))
                assertOnlyTold(told, effects, name, failed(quickPays[1]))
                expected += List(2) { listOf("PendingPaymentSucceededToast", "PaymentFailedToast") }.flatten()

                // Its own screen was told, so no message tells it.
                val shownFailure = QuickPayCompletionOutcome(
                    kind = QuickPayCompletionKind.SETTLED_FAILURE,
                    sessionNotified = true,
                )
                whenever { quickPayRepo.signalCompletion(any(), eq(quickPays[0]), any(), anyOrNull(), anyOrNull()) }
                    .thenReturn(shownFailure)
                emitNodeEvent(failed(quickPays[0]))
                advanceUntilIdle()
                assertEquals(emptyList(), effects, name)

                if (isEventFirst) emitNodeEvent(failed(hash))
                advanceUntilIdle()
                answer.complete(PaykitPayment(refusal, attempt))
                advanceUntilIdle()
                if (!isEventFirst) emitNodeEvent(failed(hash))
                advanceUntilIdle()

                assertIs<SendEffect.NavigateToError>(effects.singleOrNull(), "$name: $effects")
                sut.hideSheet()
                advanceUntilIdle()
                assertEquals<List<String>>(expected, told, name)
            }
        }
        collected.cancel()
    }

    @Test
    fun `a contact's payment keeps its success when Paykit's answer doesn't know the end yet`() = test {
        val told = stubPaymentMessages()
        for (way in ContactWay.entries) {
            val hash = "${testSendHash++}"
            val answer = payContactBy(way, hash)
            val attempt = way.stubAttempt(hash)
            sut.sendEffect.test {
                emitNodeEvent(Event.PaymentSuccessful(hash, hash, null, null))
                advanceUntilIdle()
                assertEquals(SendEffect.PaymentSuccess, awaitItem(), "$way")

                answer.complete(PaykitPayment(PaykitPayResult.Pending, attempt))
                advanceUntilIdle()
                expectNoEvents()
            }
            // So that Paykit's own notice of the end doesn't tell it again
            verify(pendingPaymentRepo).showedEnd("attempt", isPaid = true)
            clearInvocations(pendingPaymentRepo)
            sut.hideSheet()
            advanceUntilIdle()
        }
        assertEquals(emptyList(), told)
    }

    @Test
    fun `an Allowance's payment that ends while Send is open is left to the Allowance`() = test {
        val told = stubPaymentMessages()
        whenever { paykitRequests.isAutomatic(eq("0a"), any()) }.thenReturn(true)
        whenever { paykitRequests.isAttempted(eq("0a"), any()) }.thenReturn(true)
        openLightningSend(TestSend(isLink = false), hash = "02", sats = 2_000u)

        sut.sendEffect.test {
            emitNodeEvent(Event.PaymentSuccessful("0a", "0a", null, null))
            emitNodeEvent(Event.PaymentFailed("0a", "0a", reason = null))
            advanceUntilIdle()
            expectNoEvents()
        }

        assertEquals(emptyList(), told)
    }

    @Test
    fun `a payment Paykit made that ends once Send is closed or shows another is left to Paykit's outcome`() = test {
        val told = stubPaymentMessages()
        stubSentActivity()
        whenever { paykitRequests.isAttempted(eq("0a"), any()) }.thenReturn(true)
        for (isOpen in listOf(true, false)) {
            openLightningSend(TestSend(isLink = false), hash = "02", sats = 2_000u)
            if (!isOpen) sut.hideSheet()

            emitNodeEvent(Event.PaymentSuccessful("0a", "0a", null, null))
            emitNodeEvent(Event.PaymentFailed("0a", "0a", reason = null))
            advanceUntilIdle()

            assertEquals(emptyList(), told, "Open: $isOpen")
            assertEquals(isOpen, sut.currentSheet.value is Sheet.Send)
        }
    }

    @Test
    fun `a payment's event opens its success over a send whose payment hash isn't known`() = test {
        whenever(context.getString(any())).thenReturn("text")
        stubSentActivity()
        whenever { payReviewedRequest() }.doSuspendableAnswer { awaitCancellation() }
        whenever { paykitRails.spendingOnchainQuote(any(), any(), any(), any()) }
            .thenReturn(PaykitSpendingQuote.Fee(300u, swapProvider = "Provider"))
        val lnurl = "lnurl1contactpaid"
        val pay = LnurlPayData(lnurl, "https://example.com", 1_000uL, 9_000_000uL, "[]", null, false, null)
        whenever(coreService.decode(lnurl)).thenReturn(Scanner.LnurlPay(pay))
        val spending = BalanceState(maxSendLightningSats = 100_000u)

        assertFalse(opensOverPaidRequest("0a", spending, onchainDestination(2_000u)), "A swap")
        whenever { paykitRails.spendingOnchainQuote(any(), any(), any(), any()) }
            .thenReturn(PaykitSpendingQuote.Fee(300u, swapProvider = null))
        assertFalse(opensOverPaidRequest("0d", spending, onchainDestination(2_000u)), "A withdrawal from Spark")
        whenever(lightningRepo.canSend(any())).thenReturn(true)
        val destination = paykitDestination(PaykitBitcoin.LIGHTNING_LNURL, lnurl, PaykitBitcoin.amount(2_000u))
        assertFalse(opensOverPaidRequest("0b", spending, destination), "An LNURL of the contact")

        val input = "lnurl1quickpay"
        val data = LnurlPayData(input, "https://example.com", 1_000_000uL, 1_000_000uL, "[]", null, false, null)
        enableQuickPay()
        whenever(coreService.decode(input)).thenReturn(Scanner.LnurlPay(data))
        whenever(lightningRepo.canSend(1_000u)).thenReturn(true)
        whenever(lightningRepo.canSendWithSpark(1_000u)).thenReturn(true)
        sut.onScanResult(input)
        advanceUntilIdle()
        assertEquals(QuickPayData.LnurlPay(sats = 1_000u, data = data), sut.quickPayData.value?.data)
        assertFalse(opensSuccess("0c"), "Another payment than the QuickPay of an LNURL")
        whenever { quickPayRepo.signalCompletion(anyOrNull(), anyOrNull(), any(), anyOrNull(), anyOrNull()) }
            .thenReturn(quickPaySuccess(sut.quickPayData.value?.id))
        assertTrue(opensSuccess("0e"), "The QuickPay of an LNURL")

        val found = CompletableDeferred<Unit>()
        stubSentActivity(found)
        val told = toldByToasts()
        emitNodeEvent(Event.PaymentSuccessful("0f", "0f", paymentPreimage = null, feePaidMsat = null))
        sut.onScanResult(input)
        advanceUntilIdle()
        found.complete(Unit)
        advanceUntilIdle()
        assertEquals(listOf("PendingPaymentSucceededToast"), told, "Another QuickPay is shown by now")
    }

    @Test
    fun `a send whose sheet is built anew while it pays opens its success`() = test {
        val paid = CompletableDeferred<Result<String>>()
        balanceState.value = BalanceState(maxSendLightningSats = 100_000u)
        whenever { lightningRepo.payInvoice(any(), anyOrNull(), anyOrNull(), any()) }
            .doSuspendableAnswer { paid.await() }
        sut.showSheet(Sheet.Send())
        advanceUntilIdle()
        assertTrue(sut.beginSend(hardwareWalletId = null))
        setSendState(
            SendUiState(
                amount = 1_000u,
                isAmountInputValid = true,
                payMethod = SendMethod.LIGHTNING,
                decodedInvoice = lightningInvoice("lnbcrt1rebuilt", 1_000u),
            ),
        )
        val told = toldByToasts()
        confirmCurrentPayment()

        assertTrue(sut.beginSend(hardwareWalletId = null))
        stubSentActivity()
        sut.sendEffect.test {
            paid.complete(Result.success("010203"))
            runCurrent()
            emitNodeEvent(Event.PaymentSuccessful("010203", "010203", paymentPreimage = null, feePaidMsat = null))
            advanceUntilIdle()
            assertEquals(SendEffect.PaymentSuccess, awaitItem())
        }
        assertEquals(emptyList(), told)
    }

    /** Whether the success event of [paymentHash] opens its screen, and not a message that tells it. */
    private suspend fun TestScope.opensSuccess(paymentHash: String): Boolean {
        val told = toldByToasts()
        val effects = mutableListOf<SendEffect>()
        val collected = launch { sut.sendEffect.collect { effects += it } }
        runCurrent()
        emitNodeEvent(Event.PaymentSuccessful(paymentHash, paymentHash, paymentPreimage = null, feePaidMsat = null))
        advanceUntilIdle()
        collected.cancel()
        val isOpened = effects == listOf(SendEffect.PaymentSuccess)
        assertEquals(if (isOpened) emptyList() else listOf("PendingPaymentSucceededToast"), told, paymentHash)
        assertEquals(if (isOpened) listOf(SendEffect.PaymentSuccess) else emptyList(), effects, paymentHash)
        return isOpened
    }

    @Test
    fun `a link opened while the payment before it goes out can be paid`() = test {
        val ended = CompletableDeferred<Unit>()
        val link = reviewAndGetLink()
        val sent = Result.success<OnchainSendOutcome>(OnchainSendOutcome.Accepted("txid"))
        stubOnchainSend("bcrt1qreviewed", 1_000u, sent, ended = ended)
        confirmCurrentPayment()
        sut.setSendEvent(SendEvent.PayConfirmed)
        advanceUntilIdle()
        verifyOnchainSendCount(1)

        openLink(link)
        stubSuccessfulOnchainSend(REGTEST_ADDRESS, 30_000u)
        confirmCurrentPayment()

        verifyOnchainSendCount(2)
        ended.complete(Unit)
    }

    @Test
    fun `one payment link can't be paid twice from Send`() = test {
        val reviewed = "lnbcrt1reviewed"
        val link = "lnurl1fixedquickpay"
        val data = LnurlPayData(link, "https://example.com/callback", 1_000_000uL, 1_000_000uL, "[]", null, false, null)
        val invoice = lightningInvoice("lnbcrt1second", 1_000u)
        whenever(coreService.decode(link)).thenReturn(Scanner.LnurlPay(data))
        whenever(lightningRepo.canSend(any())).thenReturn(true)
        whenever { lightningRepo.fetchLnurlInvoice(any(), any(), anyOrNull()) }.thenReturn(Result.success(invoice))
        whenever(lightningRepo.payInvoice(any(), anyOrNull())).thenReturn(Result.success("second"))
        stubLightningScan(reviewed, 2_000u)
        balanceState.value = BalanceState(maxSendLightningSats = 100_000u)
        sut.setIsAuthenticated(true)
        sut.onScanResult(reviewed)
        advanceUntilIdle()
        assertEquals(Sheet.Send(SendRoute.Confirm), sut.currentSheet.value)
        val navController = NavHostController(ApplicationProvider.getApplicationContext()).apply {
            navigatorProvider.addNavigator(ComposeNavigator())
            graph = createGraph(startDestination = SendRoute.Confirm) {
                composable<SendRoute.Amount> {}
                composable<SendRoute.Confirm> {}
                composable<SendRoute.UsdtReview> {}
                composable<SendRoute.QuickPay> {}
                composable<SendRoute.Error> {}
            }
        }
        enableQuickPay()
        sut.sendEffect.test {
            sut.onScanResult(link)
            advanceUntilIdle()
            assertEquals(SendEffect.NavigateToQuickPay, expectMostRecentItem())
        }
        navController.navigateOverSendApproval(SendRoute.QuickPay)
        assertEquals(QuickPayData.LnurlPay(1_000u, data), sut.quickPayData.value?.data)

        navController.popBackStack()
        val isReviewShown = navController.currentDestination?.hasRoute<SendRoute.Confirm>() == true
        if (isReviewShown) confirmCurrentPayment()

        verify(lightningRepo, never()).payInvoice(any(), anyOrNull())
        verify(lightningRepo, never()).fetchLnurlInvoice(any(), any(), anyOrNull())
        assertFalse(isReviewShown)
    }

    @Test
    fun `a payment that fails after a link opened leaves the review of the link open`() = test {
        val finished = mock<OnchainSendAttempt> {
            on { hasPositiveEvidence } doReturn true
            on { txid } doReturn "earlier"
        }
        for (error in listOf(OnchainSendNotDispatchedError(AppError("Funds")), OnchainSendBlockedError(finished))) {
            val ended = CompletableDeferred<Unit>()
            val link = reviewAndGetLink()
            stubOnchainSend("bcrt1qreviewed", 1_000u, Result.failure(error), ended = ended)
            confirmCurrentPayment()
            openLink(link)

            ended.complete(Unit)
            advanceUntilIdle()

            assertEquals(Sheet.Send(SendRoute.Confirm), sut.currentSheet.value, "$error")
            assertEquals(REGTEST_ADDRESS to 30_000uL, sut.sendUiState.value.let { it.address to it.amount }, "$error")
        }
    }

    @Test
    fun `a link opened while a swiped lnurl payment gets its invoice is not paid`() = test {
        val link = reviewAndGetLink()
        val fetched = CompletableDeferred<Unit>()
        val bolt11 = "lnbcrt1afterlink"
        stubLnurlPayment(bolt11, description = null, payResult = Result.success("hash"))
        whenever { lightningRepo.fetchLnurlInvoice(any(), any(), anyOrNull()) }.doSuspendableAnswer {
            fetched.await()
            Result.success(lightningInvoice(bolt11, amountSats = 0uL))
        }
        sut.setSendEvent(SendEvent.PayConfirmed)
        advanceUntilIdle()
        balanceState.value = BalanceState(maxSendOnchainSats = 100_000u, maxSendLightningSats = 100_000u)
        openLink(link)

        fetched.complete(Unit)
        advanceUntilIdle()

        verifyOnchainSendCount(0)
        verify(lightningRepo, never()).payInvoice(any(), anyOrNull(), anyOrNull(), any())
        assertNull(sut.sendUiState.value.decodedInvoice)
    }

    @Test
    fun `a link opened while the tags of a swiped lnurl payment are saved leaves its comment and its error`() = test {
        val link = reviewAndGetLink()
        val saved = CompletableDeferred<Unit>()
        stubLnurlPayment("lnbcrt1commented", description = null, payResult = Result.failure(AppError("No route")))
        setSendState(sut.sendUiState.value.copy(selectedTags = persistentListOf("rent")))
        whenever {
            preActivityMetadataRepo.savePreActivityMetadata(
                any(), any(), anyOrNull(), any(), any(), any(), anyOrNull(), any(), anyOrNull(), any(),
            )
        }.doSuspendableAnswer {
            saved.await()
            Result.success(Unit)
        }
        sut.setSendEvent(SendEvent.PayConfirmed)
        advanceUntilIdle()
        balanceState.value = BalanceState(maxSendOnchainSats = 100_000u, maxSendLightningSats = 100_000u)

        assertEquals(listOf("PaymentFailedToast"), toldOverLink(link) { saved.complete(Unit) })

        verify(activityRepo).savePendingLightningMessage("010203", "thanks")
    }

    @Test
    fun `a fee refreshed after the swipe does not raise the fee the payer approved`() = test {
        var approvedFeeSats: ULong? = null
        whenever(
            lightningRepo.sendOnChain(
                any(), any(), anyOrNull(), anyOrNull(), anyOrNull(), any(), anyOrNull(),
                any(), any(), any(), any(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull(),
                paymentDeadlineAt = anyOrNull(),
                contactPublicKey = anyOrNull(),
                approvedMiningFeeSats = argThat {
                    approvedFeeSats = this
                    true
                },
                reviewHigherFee = anyOrNull(),
                recheckBeforeSubmission = any(),
                onPrepared = any(),
                paykitAttemptId = anyOrNull(),
            ),
        ).thenReturn(Result.failure(AppError("Stopped before sending")))
        balanceState.value = BalanceState(maxSendOnchainSats = 100_000u)
        // A swipe made before any fee was known approves none
        for ((swipedFeeSats, expectedFeeSats) in listOf(141L to 141uL, null to 0uL)) {
            sut.showSheet(Sheet.Send(SendRoute.Confirm))
            runCurrent()
            val reviewed = SendUiState(
                address = "bcrt1qtest",
                amount = 10_000u,
                isAmountInputValid = true,
                payMethod = SendMethod.ONCHAIN,
                selectedUtxos = persistentListOf(mock<SpendableUtxo>()),
                onchainFeeUi = OnchainFeeUi(sats = swipedFeeSats),
            )
            setSendState(reviewed)

            swipeToPay()
            runCurrent()
            // The PIN check, while a refresh estimates a higher fee
            setSendState(reviewed.copy(onchainFeeUi = OnchainFeeUi(sats = 500L)))
            sut.setSendEvent(SendEvent.PayConfirmed)
            advanceUntilIdle()

            assertEquals(expectedFeeSats, approvedFeeSats, "swipedFeeSats=$swipedFeeSats")
            sut.hideSheet()
            runCurrent()
        }
    }

    @Test
    fun `a savings sync refreshes a send moved to savings after its lightning payment failed`() = test {
        val nodeState = MutableStateFlow(LightningState(nodeLifecycleState = NodeLifecycleState.Running))
        whenever(lightningRepo.lightningState).thenReturn(nodeState)
        sut = createViewModel()
        runCurrent()
        balanceState.value = BalanceState(maxSendOnchainSats = 100_000u)
        sut.showSheet(Sheet.Send(SendRoute.Confirm))
        runCurrent()
        whenever(lightningRepo.payInvoice(any(), anyOrNull())).thenReturn(Result.failure(AppError("No route")))
        setSendState(
            SendUiState(
                amount = 10_000u,
                isAmountInputValid = true,
                payMethod = SendMethod.LIGHTNING,
                decodedInvoice = lightningInvoice("lnbcrt1fails", 10_000u),
            ),
        )
        sut.setSendEvent(SendEvent.PayConfirmed)
        advanceUntilIdle()
        assertEquals(Sheet.Send(SendRoute.Confirm), sut.currentSheet.value)
        setSendState(SendUiState(address = "bcrt1qtest", amount = 10_000u, payMethod = SendMethod.ONCHAIN))

        nodeState.value = LightningState(nodeLifecycleState = NodeLifecycleState.Running, lastSuccessfulSyncAt = 1L)
        advanceUntilIdle()

        verify(lightningRepo).determineUtxosToSpend(eq(10_000uL), any())
    }

    @Test
    fun `a withdrawal succeeding after its send stopped showing it closes nothing`() = test {
        for (replacesSheet in listOf(true, false)) {
            val withdraw = LnurlWithdrawData(
                uri = "lnurl",
                callback = "https://lnurl.test/withdraw",
                k1 = "k1-replaced-$replacesSheet",
                defaultDescription = "withdraw",
                minWithdrawable = 1_000_000u,
                maxWithdrawable = 1_000_000u,
                tag = "withdraw",
            )
            val result = CompletableDeferred<Result<LnurlWithdrawResponse>>()
            whenever(lightningRepo.createInvoiceMsats(any(), any(), any()))
                .thenReturn(Result.success("lnbcrt1withdraw"))
            whenever(lightningRepo.requestLnurlWithdraw(any(), any(), any())).doSuspendableAnswer { result.await() }
            sut.showSheet(Sheet.Send(SendRoute.WithdrawConfirm))
            runCurrent()
            setSendState(SendUiState(payMethod = SendMethod.LIGHTNING, lnurl = LnurlParams.LnurlWithdraw(withdraw)))
            sut.onWithdrawConfirmVisit("confirm")

            sut.onConfirmWithdraw()
            runCurrent()
            sut.onWithdrawConfirmVisit(null)
            if (replacesSheet) {
                // Another sheet replaces Send without a new session
                sut.showSheet(Sheet.Hardware())
            } else {
                // Back to Recipient, where a new payment is being prepared before its state resets
                setSendState(SendUiState(payMethod = SendMethod.LIGHTNING))
            }
            runCurrent()
            val shown = sut.currentSheet.value
            result.complete(Result.success(LnurlWithdrawResponse(status = "OK")))
            runCurrent()

            assertEquals(shown, sut.currentSheet.value, "replacesSheet=$replacesSheet")
            sut.hideSheet()
            runCurrent()
        }
    }

    @Test
    fun `a withdrawal succeeding while the next payment is being scanned keeps the send open`() = test {
        val withdraw = LnurlWithdrawData(
            uri = "lnurl",
            callback = "https://lnurl.test/withdraw",
            k1 = "k1-next-scan",
            defaultDescription = "withdraw",
            minWithdrawable = 1_000_000u,
            maxWithdrawable = 1_000_000u,
            tag = "withdraw",
        )
        val result = CompletableDeferred<Result<LnurlWithdrawResponse>>()
        whenever(lightningRepo.createInvoiceMsats(any(), any(), any())).thenReturn(Result.success("lnbcrt1withdraw"))
        whenever(lightningRepo.requestLnurlWithdraw(any(), any(), any())).doSuspendableAnswer { result.await() }
        val nextPayment = "lnbcrt1nextpayment"
        // The scan resets the send state, and with it the session, only after this refresh
        val refreshed = CompletableDeferred<Unit>()
        whenever(blocktankRepo.refreshInfo()).doSuspendableAnswer {
            refreshed.await()
            Result.success(Unit)
        }
        val clipData = mock<ClipData>()
        val item = mock<ClipData.Item>()
        whenever(item.text).thenReturn(nextPayment)
        whenever(clipData.getItemAt(0)).thenReturn(item)
        whenever(clipboardManager.primaryClip).thenReturn(clipData)
        sut.setIsAuthenticated(true)
        sut.showSheet(Sheet.Send(SendRoute.WithdrawConfirm))
        runCurrent()
        sut.onSheetVisible(sut.currentSheet.value)
        runCurrent()
        setSendState(SendUiState(payMethod = SendMethod.LIGHTNING, lnurl = LnurlParams.LnurlWithdraw(withdraw)))
        sut.onWithdrawConfirmVisit("confirm")

        sut.onConfirmWithdraw()
        runCurrent()
        // Back to Recipient, then paste the next payment while the withdrawal is still waiting
        sut.onWithdrawConfirmVisit(null)
        sut.setSendEvent(SendEvent.Paste)
        runCurrent()
        assertEquals(Sheet.Send(SendRoute.WithdrawConfirm), sut.currentSheet.value, "after paste")
        verify(blocktankRepo).refreshInfo()
        result.complete(Result.success(LnurlWithdrawResponse(status = "OK")))
        runCurrent()

        assertEquals(Sheet.Send(SendRoute.WithdrawConfirm), sut.currentSheet.value)
        refreshed.complete(Unit)
        sut.hideSheet()
        runCurrent()
    }

    @Test
    fun `a withdraw invoice failing after the payer left confirm shows an error toast`() = test {
        val withdraw = LnurlWithdrawData(
            uri = "lnurl",
            callback = "https://lnurl.test/withdraw",
            k1 = "k1-invoice-fails",
            defaultDescription = "withdraw",
            minWithdrawable = 1_000_000u,
            maxWithdrawable = 1_000_000u,
            tag = "withdraw",
        )
        val invoice = CompletableDeferred<Result<String>>()
        whenever(lightningRepo.createInvoiceMsats(any(), any(), any())).doSuspendableAnswer { invoice.await() }
        sut.showSheet(Sheet.Send(SendRoute.WithdrawConfirm))
        runCurrent()
        setSendState(SendUiState(payMethod = SendMethod.LIGHTNING, lnurl = LnurlParams.LnurlWithdraw(withdraw)))
        sut.onWithdrawConfirmVisit("confirm")
        clearInvocations(toastManager)

        sut.sendEffect.test {
            sut.onConfirmWithdraw()
            runCurrent()
            sut.onWithdrawConfirmVisit(null)
            invoice.complete(Result.failure(Exception()))
            runCurrent()
            expectNoEvents()
        }

        assertFalse(sut.sendUiState.value.isLoading)
        verify(toastManager).enqueue(check { assertEquals(Toast.ToastType.ERROR, it.type) })
    }

    @Suppress("UNCHECKED_CAST")
    private fun setSendState(state: SendUiState) {
        val field = AppViewModel::class.java.getDeclaredField("_sendUiState")
        field.isAccessible = true
        (field.get(sut) as MutableStateFlow<SendUiState>).value = state.copy(session = sendSessionField().getLong(sut))
    }

    private fun sendSessionField() =
        AppViewModel::class.java.getDeclaredField("sendSession").apply { isAccessible = true }

    private fun setUnifiedState(
        amount: ULong = 0u,
        payMethod: SendMethod = SendMethod.LIGHTNING,
        lightningFeeSats: Long? = null,
        lastLightningFee: Long = 0L,
    ) {
        setSendState(
            SendUiState(
                address = "bcrt1qtest",
                amount = amount,
                isUnified = true,
                payMethod = payMethod,
                lightningFeeSats = lightningFeeSats,
                lastLightningFee = lastLightningFee,
                confirmedWarnings = persistentListOf(),
                speed = TransactionSpeed.Medium,
            )
        )
        // Trigger updateCanSwitchWallet via reflection
        val method = AppViewModel::class.java.getDeclaredMethod("updateCanSwitchWallet")
        method.isAccessible = true
        method.invoke(sut)
    }

    private fun hardwareWallet(fundingBalanceSats: ULong, id: String = HARDWARE_WALLET_ID) = HwWallet(
        id = id,
        name = "Trezor",
        model = "Safe 7",
        transportType = TransportType.USB,
        isConnected = false,
        balanceSats = fundingBalanceSats,
        activities = persistentListOf(),
        fundingBalanceSats = fundingBalanceSats,
    )

    @Test
    fun `asset switching preserves the entered value when the exchange rate is unavailable`() = test {
        setSendState(
            SendUiState(
                address = REGTEST_ADDRESS,
                usdtRecipient = "0x1111111111111111111111111111111111111111",
                paykitUsesUsdt = true,
                paykitAmount = "5",
                isAmountInputValid = true,
            )
        )
        sut.setSendEvent(SendEvent.PaymentMethodSwitch)
        runCurrent()
        assertTrue(sut.sendUiState.value.paykitUsesUsdt)
        assertEquals("5", sut.sendUiState.value.paykitAmount)
        assertTrue(sut.sendUiState.value.paykitRateUnavailable)
    }

    @Test
    fun `switching from USDT to savings and back restores the entered USDT amount`() = test {
        whenever(currencyRepo.currencyState).thenReturn(
            MutableStateFlow(
                CurrencyState(
                    rates = persistentListOf(
                        FxRate(
                            symbol = "BTCUSD",
                            lastPrice = "65432.10",
                            base = "BTC",
                            baseName = "Bitcoin",
                            quote = "USD",
                            quoteName = "US Dollar",
                            currencySymbol = "$",
                            currencyFlag = "",
                            lastUpdatedAt = Clock.System.now().toEpochMilliseconds(),
                        ),
                    ),
                ),
            ),
        )
        setSendState(
            SendUiState(
                address = REGTEST_ADDRESS,
                usdtRecipient = "0x1111111111111111111111111111111111111111",
                paykitUsesUsdt = true,
                paykitAmount = "5",
                isAmountInputValid = true,
            )
        )
        sut.setSendEvent(SendEvent.PaymentMethodSelect(SendFundingSource.Savings))
        runCurrent()
        assertFalse(sut.sendUiState.value.paykitUsesUsdt)
        sut.setSendEvent(SendEvent.PaymentMethodSelect(SendFundingSource.Usdt))
        runCurrent()
        assertTrue(sut.sendUiState.value.paykitUsesUsdt)
        assertEquals(5_000_000uL, PaykitAmount.parseInput(PaykitAsset.USDT, sut.sendUiState.value.paykitAmount).atomic)
    }

    @Test
    fun `selecting USDT with an empty amount preserves whole unit entry`() = test {
        setSendState(
            SendUiState(
                address = REGTEST_ADDRESS,
                usdtRecipient = "0x1111111111111111111111111111111111111111",
                amount = 0u,
                payMethod = SendMethod.ONCHAIN,
            )
        )
        sut.setSendEvent(SendEvent.PaymentMethodSelect(SendFundingSource.Usdt))
        runCurrent()
        assertTrue(sut.sendUiState.value.paykitUsesUsdt)
        val typed = NumberPadInputHandler.handleInput("5", sut.sendUiState.value.paykitAmount, 21, 6)
        assertEquals("5", typed)
    }

    private fun releaseInfo(buildNumber: Int, isCritical: Boolean) = ReleaseInfoDTO(
        platforms = Platforms(
            android = PlatformDetails(
                version = "1.0.0",
                buildNumber = JsonPrimitive(buildNumber),
                minimumSupportedBuild = JsonPrimitive(if (isCritical) buildNumber else BuildConfig.VERSION_CODE),
            ),
        ),
    )

    @Test
    fun `a higher prepared fee is not sent under the first approval`() = test {
        var broadcasts = 0
        stubPreparedOnchainSend(preparedFeeSats = 212uL) { broadcasts++ }
        openOnchainConfirm(reviewedFeeSats = 203)

        confirmPreparedPayment()

        assertEquals(0, broadcasts)
        val review = sut.sendUiState.value
        assertTrue(review.isPreparedFeeReview)
        assertEquals(212L, review.onchainFeeUi.sats)
        assertEquals(1_000uL, review.amount)
        assertFalse(review.shouldConfirmPay)
        verify(toastManager).enqueue(
            check {
                assertEquals(Toast.ToastType.INFO, it.type)
                assertEquals("Fees changed", it.title)
                assertEquals("Fees are ₿ 9 higher", it.description)
            },
        )
        verify(formatMoneyValue).invoke(9uL)

        // A confirmation that no swipe on the actual fee asked for approves nothing.
        sut.setSendEvent(SendEvent.PayConfirmed)
        settlePreparedPayment()
        assertEquals(0, broadcasts)
        assertTrue(sut.sendUiState.value.isPreparedFeeReview)
    }

    @Test
    fun `renewed approval sends the prepared candidate once`() = test {
        var broadcasts = 0
        stubPreparedOnchainSend(preparedFeeSats = 212uL) { broadcasts++ }
        openOnchainConfirm(reviewedFeeSats = 203)
        confirmPreparedPayment()

        swipeToPay()
        settlePreparedPayment()
        assertEquals(0, broadcasts)
        assertTrue(sut.sendUiState.value.shouldConfirmPay)
        sut.setSendEvent(SendEvent.PayConfirmed)
        settlePreparedPayment()

        assertEquals(1, broadcasts)
        assertFalse(sut.sendUiState.value.isPreparedFeeReview)
        assertEquals("txid", sut.successSendUiState.value.paymentHashOrTxId)
        verifyOnchainSendCount(1)
    }

    @Test
    fun `the review of a prepared fee cannot be edited into another send`() = test {
        var broadcasts = 0
        stubPreparedOnchainSend(preparedFeeSats = 212uL) { broadcasts++ }
        openOnchainConfirm(reviewedFeeSats = 203)
        confirmPreparedPayment()
        val review = sut.sendUiState.value

        for (event in listOf(SendEvent.SpeedAndFee, SendEvent.BackToAmount, SendEvent.PaymentMethodSwitch)) {
            sut.setSendEvent(event)
            settlePreparedPayment()
        }

        sut.addTagToSelected("late")

        assertEquals(review, sut.sendUiState.value)
        assertEquals(0, broadcasts)
    }

    @Test
    fun `an equal or lower prepared fee sends without a second approval`() = test {
        for (preparedFeeSats in listOf(203uL, 190uL)) {
            var broadcasts = 0
            stubPreparedOnchainSend(preparedFeeSats) { broadcasts++ }
            openOnchainConfirm(reviewedFeeSats = 203)

            confirmPreparedPayment()

            assertEquals(1, broadcasts, "Fee $preparedFeeSats")
            assertFalse(sut.sendUiState.value.isPreparedFeeReview)
            assertEquals(203L, sut.sendUiState.value.onchainFeeUi.sats)
        }
    }

    @Test
    fun `fee warnings of a renewed approval use the prepared fee`() = test {
        var broadcasts = 0
        sut.setIsAuthenticated(true)
        stubPreparedOnchainSend(preparedFeeSats = 600uL) { broadcasts++ }
        openOnchainConfirm(reviewedFeeSats = 203)
        confirmPreparedPayment()
        assertNull(sut.sendUiState.value.showSanityWarningDialog)

        swipeToPay()
        settlePreparedPayment()

        // 600 of fee is over half the 1 000 sent, which the 203 first reviewed was not.
        assertEquals(SanityWarning.FEE_OVER_HALF_VALUE, sut.sendUiState.value.showSanityWarningDialog)
        assertFalse(sut.sendUiState.value.shouldConfirmPay)
        sut.setSendEvent(SendEvent.PayConfirmed)
        settlePreparedPayment()
        assertEquals(0, broadcasts)

        sut.setSendEvent(SendEvent.ConfirmAmountWarning(SanityWarning.FEE_OVER_HALF_VALUE))
        settlePreparedPayment()
        assertTrue(sut.sendUiState.value.shouldConfirmPay)
        sut.setSendEvent(SendEvent.PayConfirmed)
        settlePreparedPayment()

        assertEquals(1, broadcasts)
    }

    @Test
    fun `a send dismissed before its prepared fee could be reviewed is reported as not sent`() = test {
        for (leave in listOf<() -> Unit>({ sut.hideSheet() }, { sut.onSendReviewVisible(false) })) {
            var broadcasts = 0
            stubPreparedOnchainSend(preparedFeeSats = 212uL, beforeReview = leave) { broadcasts++ }
            openOnchainConfirm(reviewedFeeSats = 203)
            sut.onSendReviewVisible(true)
            clearInvocations(toastManager)

            confirmPreparedPayment()

            assertEquals(0, broadcasts)
            assertFalse(sut.sendUiState.value.isPreparedFeeReview)
            assertEquals(203L, sut.sendUiState.value.onchainFeeUi.sats)
            verifyFeeChangedNotSentToast()
        }
    }

    @Test
    fun `approving a review that no longer shows the prepared send reports it as not sent`() = test {
        var broadcasts = 0
        stubPreparedOnchainSend(preparedFeeSats = 212uL) { broadcasts++ }
        openOnchainConfirm(reviewedFeeSats = 203)
        confirmPreparedPayment()
        clearInvocations(toastManager)
        setSendState(sut.sendUiState.value.copy(amount = 2_000uL))

        confirmPreparedPayment()

        assertEquals(0, broadcasts)
        assertNull(sut.currentSheet.value)
        verifyFeeChangedNotSentToast()
    }

    @Test
    fun `leaving the confirmation during the review of a prepared fee reports the send as not sent`() = test {
        var broadcasts = 0
        stubPreparedOnchainSend(preparedFeeSats = 212uL) { broadcasts++ }
        openOnchainConfirm(reviewedFeeSats = 203)
        sut.onSendReviewVisible(true)
        confirmPreparedPayment()
        assertTrue(sut.sendUiState.value.isPreparedFeeReview)
        clearInvocations(toastManager)

        sut.onSendReviewVisible(false)
        settlePreparedPayment()

        assertEquals(0, broadcasts)
        assertFalse(sut.sendUiState.value.isPreparedFeeReview)
        verifyFeeChangedNotSentToast()
    }

    @Test
    fun `fee warnings of a max send use the drain fee it shows`() = test {
        sut.setIsAuthenticated(true)
        openOnchainConfirm(reviewedFeeSats = 600)
        setSendState(sut.sendUiState.value.copy(isMaxAmount = true))

        swipeToPay()
        advanceUntilIdle()

        assertEquals(SanityWarning.FEE_OVER_HALF_VALUE, sut.sendUiState.value.showSanityWarningDialog)
        verify(lightningRepo, never())
            .calculateTotalFee(any(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull(), any())
    }

    @Test
    fun `fee warnings of a send use the fee rates it goes out at`() = test {
        val feeRates = FeeRates(fast = 5u, mid = 2u, slow = 1u)
        whenever { lightningRepo.calculateTotalFee(any(), anyOrNull(), any(), anyOrNull(), eq(feeRates), any()) }
            .thenReturn(Result.success(600uL))
        sut.setIsAuthenticated(true)
        openOnchainConfirm(reviewedFeeSats = 600)
        setSendState(sut.sendUiState.value.copy(feeRates = feeRates))

        swipeToPay()
        advanceUntilIdle()

        assertEquals(SanityWarning.FEE_OVER_HALF_VALUE, sut.sendUiState.value.showSanityWarningDialog)
    }

    @Test
    fun `a max send shows the fee of the drain it is prepared as`() = test {
        val feeRates = FeeRates(fast = 5u, mid = 2u, slow = 1u)
        whenever {
            lightningRepo.estimateSendAllFee(PREPARED_FEE_ADDRESS, TransactionSpeed.Medium, feeRates)
        }.thenReturn(Result.success(331uL))
        whenever { lightningRepo.estimateSendAllFee(any(), eq(TransactionSpeed.Fast), anyOrNull()) }
            .thenReturn(Result.failure(AppError("no drain")))
        whenever { lightningRepo.calculateTotalFee(any(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull(), any()) }
            .thenReturn(Result.success(203uL))
        for (isMaxAmount in listOf(true, false)) {
            openOnchainConfirm(reviewedFeeSats = 1)
            setSendState(sut.sendUiState.value.copy(isMaxAmount = isMaxAmount, feeRates = feeRates))

            sut.setSendEvent(SendEvent.SpeedAndFee)
            advanceUntilIdle()

            val feeUi = sut.sendUiState.value.onchainFeeUi
            assertEquals(if (isMaxAmount) 331L else 203L, feeUi.sats, "Max $isMaxAmount")
            // A drain that cannot be estimated falls back to the fixed-amount estimate.
            assertEquals(203L, feeUi.estimates[FeeRate.FAST], "Max $isMaxAmount")
        }
    }

    private suspend fun TestScope.openOnchainConfirm(
        reviewedFeeSats: Long,
    ) {
        balanceState.value = BalanceState(maxSendOnchainSats = 100_000u)
        whenever(formatMoneyValue(any())).thenReturn("9")
        whenever(context.getString(R.string.lightning__spending_confirm__fees_changed_title))
            .thenReturn("Fees changed")
        whenever(context.getString(R.string.lightning__spending_confirm__fees_changed_network))
            .thenReturn("Fees are {amount} higher")
        whenever(context.getString(R.string.wallet__send_fee_changed_not_sent))
            .thenReturn("Fee changed, payment not sent")
        sut.showSheet(Sheet.Send(SendRoute.Confirm))
        runCurrent()
        setSendState(
            SendUiState(
                address = PREPARED_FEE_ADDRESS,
                amount = 1_000uL,
                isAmountInputValid = true,
                payMethod = SendMethod.ONCHAIN,
                speed = TransactionSpeed.Medium,
                onchainFeeUi = OnchainFeeUi(sats = reviewedFeeSats),
            ),
        )
    }

    private val grantSignupAuthUrl = "pubkyauth://signup_grant?hs=homeserver&st=invite&cid=shop.pubky.app"

    @Test
    fun `foreground refreshes contacts once and repeats only after resume or reconnect`() = test {
        pubkyPublicKey.value = testPublicKey
        pubkyContactsLoadVersion.value = 1L
        try {
            sut.startPubkyMaintenance()
            runCurrent()
            sut.startPubkyMaintenance()
            advanceTimeBy(30.seconds)
            runCurrent()
            verifyBlocking(pubkyRepo) { refreshContacts() }

            connectivityState.value = ConnectivityState.DISCONNECTED
            runCurrent()
            connectivityState.value = ConnectivityState.CONNECTED
            runCurrent()
            verifyBlocking(pubkyRepo, times(2)) { refreshContacts() }

            sut.stopPubkyMaintenance()
            runCurrent()
            sut.startPubkyMaintenance()
            runCurrent()
            verifyBlocking(pubkyRepo, times(3)) { refreshContacts() }
        } finally {
            sut.stopPubkyMaintenance()
        }
    }

    @Test
    fun `backgrounding cancels pending contact refresh and resume retries`() = test {
        pubkyPublicKey.value = testPublicKey
        pubkyContactsLoadVersion.value = 1L
        var cancelled = false
        var importCancelled = false
        whenever { pubkyRepo.refreshContacts() }.doSuspendableAnswer {
            try {
                awaitCancellation()
            } finally {
                cancelled = true
            }
        }
        whenever { pubkyRepo.importShopContacts() }.doSuspendableAnswer {
            try {
                awaitCancellation()
            } finally {
                importCancelled = true
            }
        }
        try {
            sut.startPubkyMaintenance()
            runCurrent()
            sut.stopPubkyMaintenance()
            runCurrent()
            assertTrue(cancelled)
            assertTrue(importCancelled)

            sut.startPubkyMaintenance()
            runCurrent()
            verifyBlocking(pubkyRepo, times(2)) { refreshContacts() }
            verifyBlocking(pubkyRepo, times(2)) { importShopContacts() }
        } finally {
            sut.stopPubkyMaintenance()
        }
    }

    @Test
    fun `a failed import from 3_2 repeats after a minute or a reconnect until it ends`() = test {
        pubkyPublicKey.value = testPublicKey
        pubkyContactsLoadVersion.value = 1L
        whenever { pubkyRepo.importLegacyContacts() }.thenReturn(false)
        try {
            sut.startPubkyMaintenance()
            advanceTimeBy(59.seconds)
            verifyBlocking(pubkyRepo) { importLegacyContacts() }
            advanceTimeBy(2.seconds)
            verifyBlocking(pubkyRepo, times(2)) { importLegacyContacts() }

            connectivityState.value = ConnectivityState.DISCONNECTED
            advanceTimeBy(10.minutes)
            verifyBlocking(pubkyRepo, times(2)) { importLegacyContacts() }

            whenever { pubkyRepo.importLegacyContacts() }.thenReturn(true)
            connectivityState.value = ConnectivityState.CONNECTED
            advanceTimeBy(10.minutes)
            verifyBlocking(pubkyRepo, times(3)) { importLegacyContacts() }
        } finally {
            sut.stopPubkyMaintenance()
        }
    }

    @Test
    fun `a message that something isn't confirmed yet goes with its identity`() = test {
        // The session of the same identity comes back after the start.
        pubkyPublicKey.value = null
        runCurrent()
        pubkyPublicKey.value = testPublicKey
        runCurrent()
        verify(toastManager, never()).dismissTagged(any())

        signInEnds.emit(Unit)
        runCurrent()

        verify(toastManager).dismissTagged("PaymentRequestUnconfirmedToast")
    }

    @Test
    fun `ended plans are told only to their identity, with the app open and unlocked`() = test {
        val title = "Subscriptions"
        whenever(context.getString(R.string.subscriptions__title)).thenReturn(title)
        whenever(context.getString(R.string.subscriptions__ended_by_update)).thenReturn("Ended")
        whenever { pubkyRepo.tellLegacyEndedPlans(any(), any()) }.doSuspendableAnswer {
            it.getArgument<suspend () -> Unit>(1)()
            legacyEndedPlans.value = null
        }
        val toast = Toast(
            type = Toast.ToastType.INFO,
            title = title,
            description = "Ended",
            autoHide = false,
            testTag = "SubscriptionsEndedToast",
            interruptible = false,
        )
        val plans = PaykitLegacyImport.EndedPlans(testPublicKey, isAllElseIn = true)
        sut.setIsAuthenticated(false)
        pubkyPublicKey.value = testPublicKey
        try {
            sut.startPubkyMaintenance()
            legacyEndedPlans.value = plans
            runCurrent()
            verify(toastManager, never()).enqueue(toast)

            sut.stopPubkyMaintenance()
            sut.setIsAuthenticated(true)
            runCurrent()
            verify(toastManager, never()).enqueue(toast)

            pubkyPublicKey.value = "pubky" + "y".repeat(52)
            sut.startPubkyMaintenance()
            runCurrent()
            verify(toastManager, never()).enqueue(toast)

            pubkyPublicKey.value = testPublicKey
            runCurrent()
            verify(toastManager).enqueue(toast)
            verifyBlocking(pubkyRepo) { tellLegacyEndedPlans(eq(plans), any()) }

            // Another toast is in front of it. A lock, a sign-out or the app going to the background takes it back.
            val leaving = listOf(
                { sut.setIsAuthenticated(false) } to { sut.setIsAuthenticated(true) },
                { pubkyPublicKey.value = null } to { pubkyPublicKey.value = testPublicKey },
                { sut.stopPubkyMaintenance() } to { sut.startPubkyMaintenance() },
            )
            leaving.forEachIndexed { index, (leave, comeBack) ->
                toastState.value = toast.copy(title = "In front")
                runCurrent()
                verify(toastManager, times(index)).dismiss(toast)
                leave()
                runCurrent()
                verify(toastManager, times(index + 1)).dismiss(toast)
                assertEquals(plans, legacyEndedPlans.value)
                comeBack()
                runCurrent()
                verify(toastManager, times(index + 2)).enqueue(toast)
            }

            toastState.value = toast
            runCurrent()
            assertNull(legacyEndedPlans.value)
            sut.setIsAuthenticated(false)
            sut.stopPubkyMaintenance()
            runCurrent()
            verify(toastManager, times(leaving.size)).dismiss(toast)

            // Once shown it stays until closed, but not for the next identity.
            pubkyPublicKey.value = "pubky" + "y".repeat(52)
            runCurrent()
            verify(toastManager, times(leaving.size + 1)).dismiss(toast)
        } finally {
            sut.stopPubkyMaintenance()
        }
    }

    @Test
    fun `a paykit error of a contact import or any other action shows a retry hint`() = test {
        whenever(context.getString(R.string.other__try_again)).thenReturn("Please try again.")
        clearInvocations(toastManager)

        contactImportFailure.value = WalletException.Closed()
        advanceUntilIdle()
        sut.toast(WalletException.Closed())

        verify(toastManager, times(2)).enqueue(check { assertEquals("Please try again.", it.description) })
    }

    @Test
    fun `new Shop contacts import every ten seconds while the app is open`() = test {
        pubkyPublicKey.value = testPublicKey
        val imported = CompletableDeferred<Unit>()
        whenever { pubkyRepo.importShopContacts() }.doSuspendableAnswer {
            imported.await()
            Result.success(Unit)
        }
        try {
            sut.startPubkyMaintenance()
            runCurrent()
            // Until the saved contacts are read, there is no list to add a seller to.
            verifyBlocking(pubkyRepo, never()) { importShopContacts() }

            pubkyContactsLoadVersion.value = 1L
            advanceTimeBy(30.seconds)
            runCurrent()
            verifyBlocking(pubkyRepo) { importShopContacts() }

            imported.complete(Unit)
            runCurrent()
            advanceTimeBy(10.seconds)
            runCurrent()
            verifyBlocking(pubkyRepo, times(2)) { importShopContacts() }
        } finally {
            sut.stopPubkyMaintenance()
        }
    }

    @Test
    fun `foreground starts identity republish once and restarts after stopping`() = test {
        try {
            sut.startPubkyMaintenance()
            runCurrent()
            verify(pubkyRepo).republishIdentityIfNeeded()

            sut.startPubkyMaintenance()
            runCurrent()
            verify(pubkyRepo).republishIdentityIfNeeded()

            sut.stopPubkyMaintenance()
            sut.startPubkyMaintenance()
            runCurrent()
            verify(pubkyRepo, times(2)).republishIdentityIfNeeded()
        } finally {
            sut.stopPubkyMaintenance()
        }
    }

    @Test
    fun `network restoration republishes identity and retries the saved session`() = test {
        pubkyPublicKey.value = testPublicKey
        sut.startPubkyMaintenance()
        try {
            advanceTimeBy(30.seconds)
            runCurrent()
            clearInvocations(pubkyRepo)

            connectivityState.value = ConnectivityState.DISCONNECTED
            runCurrent()
            advanceTimeBy(110.seconds)
            runCurrent()
            verify(pubkyRepo, never()).republishIdentityIfNeeded()

            connectivityState.value = ConnectivityState.CONNECTED
            runCurrent()
            verify(pubkyRepo).republishIdentityIfNeeded()
            verify(pubkyRepo).retryDeferredSessionRestoration()
        } finally {
            sut.stopPubkyMaintenance()
        }
    }

    @Test
    fun `session restore and identity republish follow maintenance intervals`() = test {
        pubkyPublicKey.value = testPublicKey
        sut.startPubkyMaintenance()
        try {
            for (interval in listOf(30.seconds, 60.seconds, 60.seconds, 60.seconds)) {
                runCurrent()
                clearInvocations(pubkyRepo)
                advanceTimeBy(interval - 1.milliseconds)
                runCurrent()
                verify(pubkyRepo, never()).republishIdentityIfNeeded()
                verify(pubkyRepo, never()).restoreSessionIfNeeded()

                advanceTimeBy(1.milliseconds)
                runCurrent()
                verify(pubkyRepo).republishIdentityIfNeeded()
                verify(pubkyRepo).restoreSessionIfNeeded()
            }
        } finally {
            sut.stopPubkyMaintenance()
        }
    }

    @Test
    fun `slow Shop import does not delay identity maintenance`() = test {
        pubkyPublicKey.value = testPublicKey
        pubkyContactsLoadVersion.value = 1L
        whenever { pubkyRepo.importShopContacts() }.doSuspendableAnswer { awaitCancellation() }
        sut.startPubkyMaintenance()
        try {
            runCurrent()
            clearInvocations(pubkyRepo)
            advanceTimeBy(30.seconds)
            runCurrent()
            verify(pubkyRepo).republishIdentityIfNeeded()
        } finally {
            sut.stopPubkyMaintenance()
        }
    }

    @Test
    fun `offline maintenance skips the identity, the session and the contacts`() = test {
        pubkyPublicKey.value = testPublicKey
        pubkyContactsLoadVersion.value = 1L
        connectivityState.value = ConnectivityState.DISCONNECTED
        runCurrent()
        clearInvocations(pubkyRepo)

        sut.startPubkyMaintenance()
        try {
            advanceTimeBy(210.seconds)
            runCurrent()
            verify(pubkyRepo, never()).republishIdentityIfNeeded()
            verify(pubkyRepo, never()).restoreSessionIfNeeded()
            verify(pubkyRepo, never()).retryDeferredSessionRestoration()
            verifyBlocking(pubkyRepo, never()) { refreshContacts() }
            verifyBlocking(pubkyRepo, never()) { importShopContacts() }
        } finally {
            sut.stopPubkyMaintenance()
        }
    }

    @Test
    fun `stopped maintenance skips reconnect and identity republish`() = test {
        sut.startPubkyMaintenance()
        runCurrent()
        sut.stopPubkyMaintenance()
        clearInvocations(pubkyRepo)

        connectivityState.value = ConnectivityState.DISCONNECTED
        runCurrent()
        connectivityState.value = ConnectivityState.CONNECTED
        runCurrent()
        verify(pubkyRepo, never()).republishIdentityIfNeeded()

        advanceTimeBy(210.seconds)
        runCurrent()
        verify(pubkyRepo, never()).republishIdentityIfNeeded()
    }

    @Test
    fun `app resume and connectivity restoration retry the saved Pubky session`() = test {
        clearInvocations(pubkyRepo)
        connectivityState.value = ConnectivityState.DISCONNECTED
        sut.onAppResumed()
        verify(pubkyRepo, never()).restoreSessionIfNeeded()

        connectivityState.value = ConnectivityState.CONNECTED
        verify(pubkyRepo).restoreSessionIfNeeded()
        clearInvocations(pubkyRepo)

        sut.onAppResumed()
        verify(pubkyRepo).restoreSessionIfNeeded()
    }

    @Test
    fun `a pubky auth deeplink shows no sheet when the wallet changes while it reads the secret key`() = test {
        enablePaykitUi()
        pubkyPublicKey.value = testPublicKey
        whenever(pubkyRepo.hasSecretKey()).doSuspendableAnswer {
            walletGeneration++
            true
        }

        sut.handleDeeplinkIntent(Intent(Intent.ACTION_VIEW, "pubkyauth://auth?caps=/pub/paykit/v0/:rw".toUri()))
        advanceUntilIdle()

        verifyBlocking(pubkyRepo) { hasSecretKey() }
        assertNull(sut.currentSheet.value)
        verify(toastManager, never()).enqueue(any())
    }

    @Test
    fun `a pubky auth sheet waiting on the open sheet's transition is dropped when the wallet changes`() = test {
        enablePaykitUi()
        pubkyPublicKey.value = testPublicKey
        whenever(pubkyRepo.hasSecretKey()).thenReturn(true)
        sut.showSheet(Sheet.ConnectionClosed)
        advanceUntilIdle()

        sut.handleDeeplinkIntent(Intent(Intent.ACTION_VIEW, "pubkyauth://auth?caps=/pub/paykit/v0/:rw".toUri()))
        // The open sheet closes first; the auth sheet waits out the transition before it shows.
        repeat(100) { if (sut.currentSheet.value != null) advanceTimeBy(50) }
        assertNull(sut.currentSheet.value)
        walletGeneration++
        advanceUntilIdle()

        assertNull(sut.currentSheet.value)
    }

    @Test
    fun `a login scan for a changed wallet leaves the transition under way alone`() = test {
        val data = LnurlAuthData(uri = "lnurl1stalewalletauth", tag = "login", k1 = "k1", domain = "example.com")
        val scanGeneration = walletGeneration
        sut.showSheet(Sheet.ConnectionClosed)
        advanceUntilIdle()
        sut.showSheet(Sheet.ForceTransfer)
        runCurrent()
        walletGeneration++

        sut.onScanLnurlAuth(data, fromMainScanner = true, walletGeneration = scanGeneration)
        advanceUntilIdle()

        assertEquals(Sheet.ForceTransfer, sut.currentSheet.value)
    }

    @Test
    fun `an LNURL pay without capacity shows no toast once the wallet changed`() = test {
        val input = "lnurl1nocapacity"
        whenever(coreService.decode(input)).thenReturn(
            Scanner.LnurlPay(
                LnurlPayData(input, "https://example.com/callback", 1_000_000uL, 1_000_000uL, "[]", null, false, null)
            )
        )
        whenever(lightningRepo.canSend(1_000uL)).thenAnswer {
            walletGeneration++
            false
        }
        clearInvocations(toastManager)

        sut.onScanResult(input)
        advanceUntilIdle()

        verifyBlocking(lightningRepo) { canSend(1_000uL) }
        verify(toastManager, never()).enqueue(any())
    }

    @Test
    fun `pubky auth deeplink shows approval sheet when Paykit UI is enabled`() = test {
        enablePaykitUi()
        pubkyPublicKey.value = testPublicKey
        whenever(pubkyRepo.hasSecretKey()).thenReturn(true)
        val authUrl = "pubkyauth://auth?caps=/pub/paykit/v0/:rw"

        sut.handleDeeplinkIntent(Intent(Intent.ACTION_VIEW, authUrl.toUri()))
        advanceUntilIdle()

        assertEquals(Sheet.PubkyAuth(authUrl), sut.currentSheet.value)
    }

    @Test
    fun `pubky auth deeplink for another pubky is refused before the Ring hint`() = test {
        enablePaykitUi()
        pubkyPublicKey.value = testPublicKey
        whenever(pubkyRepo.hasSecretKey()).thenReturn(false)
        val authUrl = "pubkyauth://signin_grant?caps=/pub/paykit/v0/:rw" +
            "&spk=8um71us3fyw6h8wbcxb5ar3rwusy1a6u49956ikzojg3gcwd1dty"
        whenever(pubkyRepo.validExpectedSigner(authUrl))
            .thenReturn("8um71us3fyw6h8wbcxb5ar3rwusy1a6u49956ikzojg3gcwd1dty")

        sut.handleDeeplinkIntent(Intent(Intent.ACTION_VIEW, authUrl.toUri()))
        advanceUntilIdle()

        assertNull(sut.currentSheet.value)
        verify(context).getString(R.string.profile__auth_error_other_pubky, "8um7...1dty")
        verify(context, never()).getString(R.string.pubky_auth__use_ring)
    }

    @Test
    fun `pubky auth deeplink that is invalid is not reported as meant for another pubky`() = test {
        enablePaykitUi()
        pubkyPublicKey.value = testPublicKey
        whenever(pubkyRepo.hasSecretKey()).thenReturn(true)
        val invalidLinks = listOf(
            "pubkyauth://signin_grant?caps=/pub/paykit/v0/:rw&spk=ye${"y".repeat(50)}",
            "pubkyauth://signin_grant?caps=/pub/paykit/v0/:rw&relay=ftp%3A%2F%2Frelay.example%2Finbox%2F" +
                "&spk=8um71us3fyw6h8wbcxb5ar3rwusy1a6u49956ikzojg3gcwd1dty",
        )

        invalidLinks.forEach { authUrl ->
            whenever(pubkyRepo.validExpectedSigner(authUrl)).thenReturn(null)

            sut.handleDeeplinkIntent(Intent(Intent.ACTION_VIEW, authUrl.toUri()))
            advanceUntilIdle()

            assertEquals(Sheet.PubkyAuth(authUrl), sut.currentSheet.value)
            sut.hideSheet()
            advanceUntilIdle()
        }
        verify(context, never()).getString(eq(R.string.profile__auth_error_other_pubky), any())
    }

    @Test
    fun `cold pubky auth deeplink waits for settings identity and wallet unlock`() = test {
        val initialized = CompletableDeferred<Unit>()
        whenever(pubkyRepo.awaitInitialization()).doSuspendableAnswer { initialized.await() }
        whenever(pubkyRepo.hasSecretKey()).thenReturn(true)
        val authUrl = "pubkyauth://signin_grant?caps=/pub/paykit/v0/:rw"

        sut.handleDeeplinkIntent(Intent(Intent.ACTION_VIEW, authUrl.toUri()))
        runCurrent()

        assertNull(sut.currentSheet.value)
        verify(context, never()).getString(R.string.pubky_auth__no_identity)
        settingsData.value = SettingsData(isPinEnabled = true)
        sut.resetIsAuthenticatedState()
        isPaykitEnabled.value = true
        pubkyPublicKey.value = testPublicKey
        initialized.complete(Unit)
        advanceUntilIdle()

        assertNull(sut.currentSheet.value)
        sut.setIsAuthenticated(true)
        advanceUntilIdle()

        assertEquals(Sheet.PubkyAuth(authUrl), sut.currentSheet.value)
        verify(pubkyRepo, never()).approveAuth(any(), any(), any())
    }

    @Test
    fun `cold pubky auth deeplink timeout releases scan lock`() = test {
        enablePaykitUi()
        advanceUntilIdle()
        sut.setIsAuthenticated(true)
        whenever(pubkyRepo.awaitInitialization()).doSuspendableAnswer { awaitCancellation() }
        whenever(pubkyRepo.hasIdentity()).thenReturn(true)
        whenever(context.getString(R.string.pubky_auth__identity_unavailable))
            .thenReturn("Couldn't Load Your Pubky Profile")
        val authUrl = "pubkyauth://signin_grant?caps=/pub/paykit/v0/:rw"
        val bolt11 = "lnbcrt1posttimeoutscan"
        stubLightningScan(bolt11 = bolt11, amountSats = 500u)
        balanceState.value = BalanceState(maxSendLightningSats = 100_000u)

        sut.handleDeeplinkIntent(Intent(Intent.ACTION_VIEW, authUrl.toUri()))
        advanceTimeBy(AppViewModel.PUBKY_AUTH_DEEPLINK_TIMEOUT.inWholeMilliseconds)
        runCurrent()

        assertNull(sut.currentSheet.value)
        verify(pubkyRepo, never()).hasSecretKey()
        val errorToast = argumentCaptor<Toast>().run {
            verify(toastManager, times(2)).enqueue(capture())
            lastValue
        }
        assertEquals(Toast.ToastType.ERROR, errorToast.type)
        assertEquals("Couldn't Load Your Pubky Profile", errorToast.title)

        sut.onScanResult(bolt11)
        advanceUntilIdle()

        assertEquals(Sheet.Send(SendRoute.Confirm), sut.currentSheet.value)
    }

    @Test
    fun `a pubky auth deeplink that times out after the wallet changed shows no error`() = test {
        enablePaykitUi()
        advanceUntilIdle()
        sut.setIsAuthenticated(true)
        whenever(pubkyRepo.awaitInitialization()).doSuspendableAnswer { awaitCancellation() }
        whenever(pubkyRepo.hasIdentity()).thenReturn(true)

        sut.handleDeeplinkIntent(Intent(Intent.ACTION_VIEW, "pubkyauth://signin_grant?caps=/pub/paykit/v0/:rw".toUri()))
        runCurrent()
        walletGeneration++
        advanceTimeBy(AppViewModel.PUBKY_AUTH_DEEPLINK_TIMEOUT.inWholeMilliseconds)
        runCurrent()

        // Only the wait toast shows: the timeout's error is for the wallet that left.
        verify(toastManager, times(1)).enqueue(any())
    }

    @Test
    fun `a pubky auth deeplink shows no error when the wallet changes while it reads the identity`() = test {
        enablePaykitUi()
        advanceUntilIdle()
        sut.setIsAuthenticated(true)
        whenever(pubkyRepo.awaitInitialization()).doSuspendableAnswer { awaitCancellation() }
        var identityReads = 0
        // The first read shows the wait toast; the second, after the timeout, picks the error toast.
        whenever(pubkyRepo.hasIdentity()).doSuspendableAnswer {
            if (++identityReads == 2) walletGeneration++
            true
        }

        sut.handleDeeplinkIntent(Intent(Intent.ACTION_VIEW, "pubkyauth://signin_grant?caps=/pub/paykit/v0/:rw".toUri()))
        advanceTimeBy(AppViewModel.PUBKY_AUTH_DEEPLINK_TIMEOUT.inWholeMilliseconds)
        runCurrent()

        // Only the wait toast shows: the error is for the wallet that left.
        verify(toastManager, times(1)).enqueue(any())
    }

    @Test
    fun `locked payment scan runs after a pubky auth deeplink waiting for identity`() = test {
        enablePaykitUi()
        advanceUntilIdle()
        sut.setIsAuthenticated(true)
        val initialized = CompletableDeferred<Unit>()
        whenever(pubkyRepo.awaitInitialization()).doSuspendableAnswer { initialized.await() }
        whenever(pubkyRepo.hasSecretKey()).thenReturn(true)
        val bolt11 = "lnbcrt1lockedreplacementscan"
        stubLightningScan(bolt11 = bolt11, amountSats = 500u)
        balanceState.value = BalanceState(maxSendLightningSats = 100_000u)

        sut.handleDeeplinkIntent(Intent(Intent.ACTION_VIEW, "pubkyauth://signin_grant".toUri()))
        runCurrent()
        settingsData.value = SettingsData(isPinEnabled = true)
        sut.resetIsAuthenticatedState()
        runCurrent()
        sut.onScanResult(bolt11)
        runCurrent()
        pubkyPublicKey.value = testPublicKey
        initialized.complete(Unit)
        advanceUntilIdle()
        assertNull(sut.currentSheet.value)

        sut.setIsAuthenticated(true)
        advanceUntilIdle()

        assertEquals(Sheet.PubkyAuth("pubkyauth://signin_grant"), sut.currentSheet.value)

        sut.hideSheet()
        advanceUntilIdle()

        assertEquals(Sheet.Send(SendRoute.Confirm), sut.currentSheet.value)
        assertEquals(bolt11, sut.sendUiState.value.addressInput)
    }

    @Test
    fun `links opened on the PIN screen open the sign-in first and the payment once after it`() = test {
        enablePaykitUi()
        advanceUntilIdle()
        pubkyPublicKey.value = testPublicKey
        whenever(pubkyRepo.hasSecretKey()).thenReturn(true)
        val bolt11 = "lnbcrt1pinscreenscan"
        stubLightningScan(bolt11 = bolt11, amountSats = 500u)
        balanceState.value = BalanceState(maxSendLightningSats = 100_000u)
        val authUrl = "pubkyauth://signin_grant"
        listOf(listOf(authUrl, "lightning:$bolt11"), listOf("lightning:$bolt11", authUrl)).forEach { links ->
            sut.setIsAuthenticated(true)
            settingsData.value = SettingsData(isPinEnabled = true)
            sut.resetIsAuthenticatedState()
            advanceUntilIdle()

            links.forEach { sut.handleDeeplinkIntent(Intent(Intent.ACTION_VIEW, it.toUri())) }
            advanceUntilIdle()
            assertNull(sut.currentSheet.value)
            sut.setIsAuthenticated(true)
            advanceUntilIdle()

            assertEquals(Sheet.PubkyAuth(authUrl), sut.currentSheet.value)
            sut.hideSheet()
            advanceUntilIdle()
            assertEquals(Sheet.Send(SendRoute.Confirm), sut.currentSheet.value)
            assertEquals(bolt11, sut.sendUiState.value.addressInput)
            sut.hideSheet()
            advanceUntilIdle()
            assertNull(sut.currentSheet.value)
        }
    }

    @Test
    fun `newer sign-in link opened on the PIN screen wins over an older waiting one`() = test {
        enablePaykitUi()
        advanceUntilIdle()
        sut.setIsAuthenticated(true)
        val initialized = CompletableDeferred<Unit>()
        whenever(pubkyRepo.awaitInitialization()).doSuspendableAnswer { initialized.await() }
        whenever(pubkyRepo.hasSecretKey()).thenReturn(true)
        val older = "pubkyauth://signin_grant?caps=/pub/older/:rw"
        val newer = "pubkyauth://signin_grant?caps=/pub/newer/:rw"

        sut.handleDeeplinkIntent(Intent(Intent.ACTION_VIEW, older.toUri()))
        runCurrent()
        settingsData.value = SettingsData(isPinEnabled = true)
        sut.resetIsAuthenticatedState()
        runCurrent()
        sut.handleDeeplinkIntent(Intent(Intent.ACTION_VIEW, newer.toUri()))
        runCurrent()
        pubkyPublicKey.value = testPublicKey
        initialized.complete(Unit)
        advanceUntilIdle()
        sut.setIsAuthenticated(true)
        advanceUntilIdle()

        assertEquals(Sheet.PubkyAuth(newer), sut.currentSheet.value)
    }

    @Test
    fun `newer payment link replaces the one queued behind a pending sign-in`() = test {
        enablePaykitUi()
        advanceUntilIdle()
        pubkyPublicKey.value = testPublicKey
        whenever(pubkyRepo.hasSecretKey()).thenReturn(true)
        val older = "lnbcrt1olderscan"
        val newer = "lnbcrt1newerscan"
        stubLightningScan(bolt11 = older, amountSats = 500u)
        stubLightningScan(bolt11 = newer, amountSats = 600u)
        balanceState.value = BalanceState(maxSendLightningSats = 100_000u)
        val authUrl = "pubkyauth://signin_grant"
        sut.setIsAuthenticated(true)
        settingsData.value = SettingsData(isPinEnabled = true)
        sut.resetIsAuthenticatedState()
        advanceUntilIdle()

        sut.handleDeeplinkIntent(Intent(Intent.ACTION_VIEW, authUrl.toUri()))
        sut.handleDeeplinkIntent(Intent(Intent.ACTION_VIEW, "lightning:$older".toUri()))
        advanceUntilIdle()
        sut.setIsAuthenticated(true)
        advanceUntilIdle()
        assertEquals(Sheet.PubkyAuth(authUrl), sut.currentSheet.value)
        sut.handleDeeplinkIntent(Intent(Intent.ACTION_VIEW, "lightning:$newer".toUri()))
        advanceUntilIdle()
        assertEquals(Sheet.PubkyAuth(authUrl), sut.currentSheet.value)

        sut.hideSheet()
        advanceUntilIdle()
        assertEquals(Sheet.Send(SendRoute.Confirm), sut.currentSheet.value)
        assertEquals(newer, sut.sendUiState.value.addressInput)
        sut.hideSheet()
        advanceUntilIdle()
        assertNull(sut.currentSheet.value)
    }

    @Test
    fun `payment deeplink waits until the open pubky auth sheet closes`() = test {
        enablePaykitUi()
        advanceUntilIdle()
        sut.setIsAuthenticated(true)
        pubkyPublicKey.value = testPublicKey
        whenever(pubkyRepo.hasSecretKey()).thenReturn(true)
        val bolt11 = "lnbcrt1authsheetscan"
        stubLightningScan(bolt11 = bolt11, amountSats = 500u)
        balanceState.value = BalanceState(maxSendLightningSats = 100_000u)

        sut.handleDeeplinkIntent(Intent(Intent.ACTION_VIEW, "pubkyauth://signin_grant".toUri()))
        advanceUntilIdle()
        assertEquals(Sheet.PubkyAuth("pubkyauth://signin_grant"), sut.currentSheet.value)

        sut.handleDeeplinkIntent(Intent(Intent.ACTION_VIEW, "lightning:$bolt11".toUri()))
        advanceUntilIdle()
        assertEquals(Sheet.PubkyAuth("pubkyauth://signin_grant"), sut.currentSheet.value)

        sut.hideSheet()
        advanceUntilIdle()

        assertEquals(Sheet.Send(SendRoute.Confirm), sut.currentSheet.value)
        assertEquals(bolt11, sut.sendUiState.value.addressInput)
    }

    @Test
    fun `pubky auth deeplink shows identity required toast without a Pubky identity`() = test {
        enablePaykitUi()
        val initialized = CompletableDeferred<Unit>()
        whenever(pubkyRepo.awaitInitialization()).doSuspendableAnswer { initialized.await() }
        whenever(context.getString(R.string.pubky_auth__no_identity)).thenReturn("Pubky Identity Required")
        whenever(context.getString(R.string.pubky_auth__no_identity_desc)).thenReturn("Create a Pubky identity")
        advanceUntilIdle()

        val authUrl = "pubkyauth://auth?caps=/pub/paykit/v0/:rw"
        sut.handleDeeplinkIntent(Intent(Intent.ACTION_VIEW, authUrl.toUri()))
        runCurrent()

        verify(toastManager, never()).enqueue(any())
        initialized.complete(Unit)
        advanceUntilIdle()

        assertNull(sut.currentSheet.value)
        verify(pubkyRepo, never()).hasSecretKey()
        verify(toastManager).enqueue(
            check {
                assertEquals("Pubky Identity Required", it.title)
                assertEquals("Create a Pubky identity", it.description)
            }
        )
    }

    @Test
    fun `cold pubky auth deeplink waits for a session retry after a failed startup restore`() = test {
        enablePaykitUi()
        advanceUntilIdle()
        whenever(pubkyRepo.hasIdentity()).thenReturn(true)
        whenever(pubkyRepo.hasSecretKey()).thenReturn(true)
        var retry = CompletableDeferred<Unit>()
        whenever(pubkyRepo.awaitIdentityReady()).doSuspendableAnswer {
            retry.await()
            pubkyPublicKey.value = testPublicKey
            PubkyIdentityReadiness.Ready
        }
        listOf("pubkyauth://signin_grant?caps=/pub/paykit/v0/:rw", grantSignupAuthUrl).forEach { authUrl ->
            sut.hideSheet()
            pubkyPublicKey.value = null
            retry = CompletableDeferred()

            clearInvocations(toastManager)
            sut.handleDeeplinkIntent(Intent(Intent.ACTION_VIEW, authUrl.toUri()))
            runCurrent()

            assertNull(sut.currentSheet.value)
            val waitToast = argumentCaptor<Toast>().run {
                verify(toastManager).enqueue(capture())
                firstValue
            }
            assertTrue(waitToast.isLoading)
            assertFalse(waitToast.autoHide)
            assertEquals(AppViewModel.PUBKY_AUTH_WAIT_TOAST_TAG, waitToast.testTag)
            verify(toastManager, never()).dismiss(any())
            retry.complete(Unit)
            advanceUntilIdle()

            assertEquals(Sheet.PubkyAuth(authUrl), sut.currentSheet.value)
            verify(toastManager).dismiss(waitToast)
            verify(toastManager).enqueue(any())
        }
    }

    @Test
    fun `cold pubky auth deeplink retries a deferred session restore until it succeeds`() = test {
        enablePaykitUi()
        advanceUntilIdle()
        whenever(pubkyRepo.hasIdentity()).thenReturn(true)
        whenever(pubkyRepo.hasSecretKey()).thenReturn(true)
        var attempts = 0
        whenever(pubkyRepo.awaitIdentityReady()).doSuspendableAnswer {
            attempts++
            if (attempts < 3) return@doSuspendableAnswer PubkyIdentityReadiness.Unavailable
            pubkyPublicKey.value = testPublicKey
            PubkyIdentityReadiness.Ready
        }
        val authUrl = "pubkyauth://signin_grant?caps=/pub/paykit/v0/:rw"

        sut.handleDeeplinkIntent(Intent(Intent.ACTION_VIEW, authUrl.toUri()))
        advanceUntilIdle()

        assertEquals(3, attempts)
        assertEquals(Sheet.PubkyAuth(authUrl), sut.currentSheet.value)
        verify(toastManager).dismiss(check { assertTrue(it.isLoading) })
    }

    @Test
    fun `cold pubky auth deeplink opens the sheet with the stored key while the restore stays deferred`() = test {
        enablePaykitUi()
        advanceUntilIdle()
        whenever(pubkyRepo.hasIdentity()).thenReturn(true)
        whenever(pubkyRepo.awaitIdentityReady()).thenReturn(PubkyIdentityReadiness.Unavailable)
        whenever(pubkyRepo.localIdentityPublicKey()).thenReturn(testPublicKey)
        val authUrl = "pubkyauth://signin_grant?caps=/pub/paykit/v0/:rw"

        sut.handleDeeplinkIntent(Intent(Intent.ACTION_VIEW, authUrl.toUri()))
        advanceUntilIdle()

        assertNull(pubkyPublicKey.value)
        assertEquals(Sheet.PubkyAuth(authUrl), sut.currentSheet.value)
        verify(pubkyRepo, times(1)).awaitIdentityReady()
        verify(pubkyRepo, never()).hasSecretKey()
        verify(toastManager).dismiss(check { assertTrue(it.isLoading) })
    }

    @Test
    fun `offline cold pubky auth deeplink keeps waiting for the restore despite a stored key`() = test {
        enablePaykitUi()
        advanceUntilIdle()
        whenever(pubkyRepo.hasIdentity()).thenReturn(true)
        whenever(pubkyRepo.hasSecretKey()).thenReturn(true)
        whenever(pubkyRepo.localIdentityPublicKey()).thenReturn(testPublicKey)
        var attempts = 0
        whenever(pubkyRepo.awaitIdentityReady()).doSuspendableAnswer {
            attempts++
            if (attempts < 2) return@doSuspendableAnswer PubkyIdentityReadiness.Unavailable
            pubkyPublicKey.value = testPublicKey
            PubkyIdentityReadiness.Ready
        }
        connectivityState.value = ConnectivityState.DISCONNECTED
        val authUrl = "pubkyauth://signin_grant?caps=/pub/paykit/v0/:rw"

        sut.handleDeeplinkIntent(Intent(Intent.ACTION_VIEW, authUrl.toUri()))
        advanceTimeBy(10_000)
        runCurrent()

        assertEquals(1, attempts)
        assertNull(sut.currentSheet.value)
        connectivityState.value = ConnectivityState.CONNECTED
        advanceUntilIdle()

        assertEquals(2, attempts)
        assertEquals(Sheet.PubkyAuth(authUrl), sut.currentSheet.value)
    }

    @Test
    fun `pubky auth deeplink shows a retryable error for a saved identity it cannot restore`() = test {
        enablePaykitUi()
        whenever(pubkyRepo.hasIdentity()).thenReturn(true)
        whenever(pubkyRepo.awaitIdentityReady()).thenReturn(PubkyIdentityReadiness.Unavailable)
        whenever(context.getString(R.string.pubky_auth__identity_unavailable))
            .thenReturn("Couldn't Load Your Pubky Profile")
        whenever(context.getString(R.string.pubky_auth__identity_unavailable_desc))
            .thenReturn("Check your connection and try again.")
        advanceUntilIdle()

        listOf("pubkyauth://signin_grant", grantSignupAuthUrl).forEach { authUrl ->
            clearInvocations(pubkyRepo, toastManager)
            sut.handleDeeplinkIntent(Intent(Intent.ACTION_VIEW, authUrl.toUri()))
            advanceUntilIdle()

            assertNull(sut.currentSheet.value)
            verify(pubkyRepo, atLeast(2)).awaitIdentityReady()
            verify(context, never()).getString(R.string.pubky_auth__no_identity)
            verify(context, never()).getString(R.string.pubky_auth__already_signed_in)
            val (waitToast, errorToast) = argumentCaptor<Toast>().run {
                verify(toastManager, times(2)).enqueue(capture())
                allValues
            }
            assertTrue(waitToast.isLoading)
            verify(toastManager).dismiss(waitToast)
            assertEquals(Toast.ToastType.ERROR, errorToast.type)
            assertEquals("Couldn't Load Your Pubky Profile", errorToast.title)
            assertEquals("Check your connection and try again.", errorToast.description)
            assertEquals(Toast.VISIBILITY_TIME_LONG, errorToast.visibilityTime)
        }
    }

    @Test
    fun `global scanner shows a retryable error for a saved identity without a session`() = test {
        enablePaykitUi()
        whenever(pubkyRepo.hasIdentity()).thenReturn(true)
        whenever(context.getString(R.string.pubky_auth__identity_unavailable))
            .thenReturn("Couldn't Load Your Pubky Profile")
        advanceUntilIdle()

        listOf("pubkyauth://auth?caps=/pub/paykit/v0/:rw", grantSignupAuthUrl).forEach { authUrl ->
            clearInvocations(toastManager)
            sut.showScannerSheet()
            advanceUntilIdle()
            sut.onScannerSheetResult(authUrl)
            advanceUntilIdle()

            verify(context, never()).getString(R.string.pubky_auth__no_identity)
            verify(context, never()).getString(R.string.pubky_auth__already_signed_in)
            verify(toastManager).enqueue(check { assertEquals("Couldn't Load Your Pubky Profile", it.title) })
        }
    }

    @Test
    fun `pubky auth deeplink session retry timeout releases scan lock`() = test {
        enablePaykitUi()
        advanceUntilIdle()
        sut.setIsAuthenticated(true)
        whenever(pubkyRepo.hasIdentity()).thenReturn(true)
        whenever(pubkyRepo.awaitIdentityReady()).doSuspendableAnswer { awaitCancellation() }
        whenever(context.getString(R.string.pubky_auth__identity_unavailable_desc))
            .thenReturn("Check your connection and try again.")
        val bolt11 = "lnbcrt1postretrytimeoutscan"
        stubLightningScan(bolt11 = bolt11, amountSats = 500u)
        balanceState.value = BalanceState(maxSendLightningSats = 100_000u)

        sut.handleDeeplinkIntent(Intent(Intent.ACTION_VIEW, "pubkyauth://signin_grant".toUri()))
        advanceTimeBy(AppViewModel.PUBKY_AUTH_DEEPLINK_TIMEOUT.inWholeMilliseconds)
        runCurrent()

        assertNull(sut.currentSheet.value)
        verify(pubkyRepo, never()).hasSecretKey()
        val enqueued = argumentCaptor<Toast>().run {
            verify(toastManager, times(2)).enqueue(capture())
            allValues
        }
        verify(toastManager).dismiss(enqueued.first())
        assertEquals("Check your connection and try again.", enqueued.last().description)

        sut.onScanResult(bolt11)
        advanceUntilIdle()

        assertEquals(Sheet.Send(SendRoute.Confirm), sut.currentSheet.value)
    }

    @Test
    fun `pubky auth deeplink shows Pubky Ring toast without a usable secret key`() = test {
        enablePaykitUi()
        pubkyPublicKey.value = testPublicKey
        whenever(pubkyRepo.hasSecretKey()).thenReturn(false)
        whenever(context.getString(R.string.pubky_auth__use_ring)).thenReturn("Use Pubky Ring")
        whenever(context.getString(R.string.pubky_auth__use_ring_desc)).thenReturn("Open Pubky Ring")
        advanceUntilIdle()

        val authUrl = "pubkyauth://auth?caps=/pub/paykit/v0/:rw"
        sut.handleDeeplinkIntent(Intent(Intent.ACTION_VIEW, authUrl.toUri()))
        advanceUntilIdle()

        assertNull(sut.currentSheet.value)
        verify(context, never()).getString(R.string.pubky_auth__no_identity)
        verify(toastManager).enqueue(
            check {
                assertEquals("Use Pubky Ring", it.title)
                assertEquals("Open Pubky Ring", it.description)
            }
        )
    }

    @Test
    fun `global scanner sheet accepts pubky auth when Paykit UI is enabled`() = test {
        enablePaykitUi()
        pubkyPublicKey.value = testPublicKey
        whenever(pubkyRepo.hasSecretKey()).thenReturn(true)
        val authUrl = "pubkyauth://auth?caps=/pub/paykit/v0/:rw"

        sut.showScannerSheet()
        advanceUntilIdle()
        assertEquals(Sheet.QrScanner(readsNearby = true), sut.currentSheet.value)

        sut.onScannerSheetResult(authUrl)
        advanceUntilIdle()

        assertEquals(Sheet.PubkyAuth(authUrl), sut.currentSheet.value)
    }

    @Test
    fun `signup deeplink opens authorization without an existing identity`() = test {
        enablePaykitUi()

        sut.handleDeeplinkIntent(Intent(Intent.ACTION_VIEW, legacyAuthorizedSignupAuthUrl.toUri()))
        advanceUntilIdle()

        assertEquals(Sheet.PubkyAuth(legacyAuthorizedSignupAuthUrl), sut.currentSheet.value)
        verify(pubkyRepo, never()).hasSecretKey()
    }

    @Test
    fun `global scanner accepts authorized signup without an existing identity`() = test {
        enablePaykitUi()

        listOf(signupAuthUrl, legacyAuthorizedSignupAuthUrl, grantSignupAuthUrl).forEach { authUrl ->
            scanSignup(authUrl)
            assertEquals(Sheet.PubkyAuth(authUrl), sut.currentSheet.value)
        }
        verify(pubkyRepo, never()).hasSecretKey()
    }

    @Test
    fun `global scanner requires approval for direct signup`() = test {
        enablePaykitUi()
        listOf(directSignupAuthUrl, legacyDirectSignupAuthUrl).forEach { authUrl ->
            scanSignup(authUrl)

            assertEquals(Sheet.PubkyAuth(authUrl), sut.currentSheet.value)
            verifyBlocking(pubkyRepo, never()) { approveSignupAuth(any()) }
        }
    }

    @Test
    fun `signup deeplinks wait for unlock then require approval`() = test {
        enablePaykitUi()
        listOf(directSignupAuthUrl, legacyDirectSignupAuthUrl, signupAuthUrl, grantSignupAuthUrl).forEach { authUrl ->
            sut.hideSheet()
            settingsData.value = SettingsData(isPinEnabled = true)
            sut.resetIsAuthenticatedState()
            advanceUntilIdle()
            assertFalse(sut.isAuthenticated.value)

            sut.handleDeeplinkIntent(Intent(Intent.ACTION_VIEW, authUrl.toUri()))
            advanceUntilIdle()

            assertNull(sut.currentSheet.value)
            verifyBlocking(pubkyRepo, never()) { approveSignupAuth(any()) }

            sut.setIsAuthenticated(true)
            advanceUntilIdle()

            assertEquals(Sheet.PubkyAuth(authUrl), sut.currentSheet.value)
            verifyBlocking(pubkyRepo, never()) { approveSignupAuth(any()) }
        }
    }

    @Test
    fun `signup scan stops when already signed in`() = test {
        enablePaykitUi()
        pubkyPublicKey.value = testPublicKey
        whenever(context.getString(R.string.pubky_auth__already_signed_in)).thenReturn("Already signed in")
        scanSignup(directSignupAuthUrl)

        assertNull(sut.currentSheet.value)
        verify(pubkyRepo, never()).hasSecretKey()
        verify(toastManager).enqueue(check { assertEquals("Already signed in", it.title) })
    }

    @Test
    fun `payment deferred by the lock and reopened over the pubky auth sheet skips QuickPay`() = test {
        val bolt11 = "lnbcrt1authsheetquickpay"
        enableQuickPay()
        enablePaykitUi()
        settingsData.value = settingsData.value.copy(isPinEnabled = true)
        stubLightningScan(bolt11 = bolt11, amountSats = 500u)
        pubkyPublicKey.value = testPublicKey
        whenever(pubkyRepo.hasSecretKey()).thenReturn(true)
        advanceUntilIdle()
        sut.setIsAuthenticated(true)
        sut.lockOnBackground()
        advanceUntilIdle()
        val authUrl = "pubkyauth://signin_grant"

        sut.handleDeeplinkIntent(Intent(Intent.ACTION_VIEW, authUrl.toUri()))
        sut.handleDeeplinkIntent(Intent(Intent.ACTION_VIEW, "lightning:$bolt11".toUri()))
        advanceUntilIdle()
        sut.setIsAuthenticated(true)
        advanceUntilIdle()
        assertEquals(Sheet.PubkyAuth(authUrl), sut.currentSheet.value)
        sut.handleDeeplinkIntent(Intent(Intent.ACTION_VIEW, "lightning:$bolt11".toUri()))
        advanceUntilIdle()
        sut.hideSheet()
        advanceUntilIdle()

        assertNull(sut.quickPayData.value)
        assertEquals(Sheet.Send(SendRoute.Confirm), sut.currentSheet.value)
    }

    // region payment requests

    @Test
    fun `incoming payment request opens the existing confirm flow with its fixed amount`() = test {
        val request = incomingRequest()
        val bolt11 = "lnbcrt1paymentrequest"
        balanceState.value = BalanceState(maxSendLightningSats = 100_000u)
        stubLightningScan(bolt11 = bolt11, amountSats = 2_000u)
        whenever(lightningRepo.estimateRoutingFees(bolt11)).thenReturn(Result.success(4uL))

        openRequest(request, lightningDestination(bolt11))

        val sheet = assertIs<Sheet.Send>(sut.currentSheet.value)
        assertEquals(SendRoute.Confirm, sheet.route)
        assertFalse(sheet.isPreparing)
        assertEquals(2_000uL, sut.sendUiState.value.amount)
        assertEquals(4L, sut.sendUiState.value.lightningFeeSats)
        assertTrue(sut.sendUiState.value.isAmountInputValid)
        assertTrue(sut.sendUiState.value.isPaymentRequest)
        assertFalse(sut.sendUiState.value.isMerchantPaymentRequest)
        assertFalse(sut.sendUiState.value.isAmountEditable)
    }

    @Test
    fun `the review of a shop's request says that a merchant asks`() = test {
        val bolt11 = "lnbcrt1paymentrequest"
        balanceState.value = BalanceState(maxSendLightningSats = 100_000u)
        stubLightningScan(bolt11 = bolt11, amountSats = 2_000u)
        whenever(lightningRepo.estimateRoutingFees(bolt11)).thenReturn(Result.success(4uL))

        openRequest(incomingRequest().copy(isMerchantRequest = true), lightningDestination(bolt11))

        assertTrue(sut.sendUiState.value.isPaymentRequest)
        assertTrue(sut.sendUiState.value.isMerchantPaymentRequest)
    }

    @Test
    fun `only the review of a subscription's payment is one of a subscription`() = test {
        val bolt11 = "lnbcrt1reviewtitle"
        val destination = lightningDestination(bolt11)
        balanceState.value = BalanceState(maxSendLightningSats = 100_000u)
        stubLightningScan(bolt11 = bolt11, amountSats = 2_000u)
        lightningState.update { it.copy(nodeLifecycleState = NodeLifecycleState.Running) }
        sut.setIsAuthenticated(true)

        sut.openPaymentRequest(firstPeriod(), persistentListOf(), listOf(destination))
        advanceUntilIdle()
        assertTrue(sut.sendUiState.value.isSubscriptionPayment)
        assertFalse(sut.sendUiState.value.isInitialSubscriptionPayment)
        sut.hideSheet()
        advanceUntilIdle()

        openRequest(incomingRequest(), destination)
        assertTrue(sut.sendUiState.value.isPaymentRequest)
        assertFalse(sut.sendUiState.value.isSubscriptionPayment)
        sut.hideSheet()
        advanceUntilIdle()

        openContact(private = { listOf(destination) })
        assertEquals(testPublicKey, sut.sendUiState.value.contactPaymentId)
        assertFalse(sut.sendUiState.value.isPaymentRequest)
        assertFalse(sut.sendUiState.value.isSubscriptionPayment)
    }

    @Test
    fun `the first payment opens in place of the sheet that accepted its subscription`() = test {
        val request = incomingRequest()
        stubDestinations { refuse("waiting_for_list") }
        val accepted = Sheet.Subscription(SubscriptionRoute.Review("subscription"))
        sut.showSheet(accepted)
        runCurrent()

        sut.openFirstPayment(PaykitFirstPayment(request), from = accepted)
        advanceTimeBy(1.seconds)

        assertEquals(request, assertIs<Sheet.Send>(sut.currentSheet.value).request)
        sut.hideSheet()
    }

    @Test
    fun `the first payment tells the sheet that accepted its subscription when it can't take its place`() = test {
        val accepted = Sheet.Subscription(SubscriptionRoute.Review("subscription"))
        var isWanted = true
        var notOpened = 0
        val cases = mapOf<String, suspend () -> Boolean>(
            "the wallet isn't ready" to { true },
            "the sheet gave up on it meanwhile" to { false.also { isWanted = false } },
        )
        for ((name, hasPendingRestore) in cases) {
            sut.showSheet(accepted)
            advanceUntilIdle()
            isWanted = true
            notOpened = 0
            val answer = CompletableDeferred<Unit>()
            whenever { backupRepo.hasPendingWalletRestore() }.doSuspendableAnswer {
                answer.await()
                hasPendingRestore()
            }

            sut.openFirstPayment(
                payment = PaykitFirstPayment(incomingRequest()),
                from = accepted,
                isWanted = { isWanted },
                onNotOpened = { notOpened++ },
            )
            runCurrent()
            assertEquals(0, notOpened, name)
            answer.complete(Unit)
            advanceUntilIdle()

            assertEquals(1, notOpened, name)
            assertSame(accepted, sut.currentSheet.value, name)
        }
    }

    @Test
    fun `the first payment leaves a sheet that came up meanwhile, or a closed one closed`() = test {
        val accepted = Sheet.Subscription(SubscriptionRoute.Review("subscription"))
        // Another review of the same subscription is a sheet of its own.
        for (other in listOf(Sheet.PaymentRequests, Sheet.Subscription(accepted.route), null)) {
            sut.showSheet(accepted)
            advanceUntilIdle()
            if (other == null) sut.hideSheet() else sut.showSheet(other)
            advanceUntilIdle()

            sut.openFirstPayment(PaykitFirstPayment(incomingRequest()), from = accepted)
            advanceUntilIdle()

            assertEquals(other, sut.currentSheet.value)
        }
    }

    @Test
    fun `a request whose review gets no answer closes at once, without waiting for what the wallet lists`() = test {
        whenever { paykitRequests.incomingRequests() }.doSuspendableAnswer { awaitCancellation() }
        stubDestinations { throw PaykitRequestsError.NoAnswer() }
        whenever(paykitRequests.refusalCode(any())).thenReturn("transport_no_answer")
        sut.setIsAuthenticated(true)

        sut.openPaymentRequest(incomingRequest())
        advanceUntilIdle()

        assertNull(sut.currentSheet.value)
        verify(toastManager).enqueue(check { assertEquals("PaymentRequestContactToast", it.testTag) })
    }

    @Test
    fun `a request that opens by itself waits, not shown yet, for a deletion opened before its sheet`() = test {
        val request = incomingRequest()
        val ways = listOf(lightningDestination("lnbcrt1behinddeletion"))
        stubLightningScan(bolt11 = "lnbcrt1behinddeletion", amountSats = 2_000u)
        balanceState.value = BalanceState(maxSendLightningSats = 100_000u)
        lightningState.update { it.copy(nodeLifecycleState = NodeLifecycleState.Running) }
        sut.setIsAuthenticated(true)
        val restoreRead = CompletableDeferred<Boolean>()
        whenever { backupRepo.hasPendingWalletRestore() }.doSuspendableAnswer { restoreRead.await() }
        val sheets = mutableListOf<Sheet>()
        backgroundScope.launch { sut.currentSheet.collect { sheet -> sheet?.let(sheets::add) } }

        sut.openPaymentRequest(request, persistentListOf(), ways, opensByItself = true)
        runCurrent()
        sut.setProfileDeletionOpen(true)
        restoreRead.complete(false)
        advanceUntilIdle()
        assertEquals(emptyList(), sheets)
        verifyBlocking(paymentRequestPresenter, never()) { markShown(any()) }

        // Presented again once the deletion is closed.
        sut.setProfileDeletionOpen(false)
        sut.openPaymentRequest(request, persistentListOf(), ways, opensByItself = true)
        advanceUntilIdle()
        assertEquals(request, assertIs<Sheet.Send>(sut.currentSheet.value).request)
        assertEquals(1, sheets.distinctBy { (it as Sheet.Send).request }.size)
        sut.hideSheet()
    }

    @Test
    fun `a request the user opened opens also while a deletion is open`() = test {
        val request = incomingRequest()
        stubDestinations { refuse("waiting_for_list") }
        sut.setIsAuthenticated(true)
        sut.setProfileDeletionOpen(true)

        sut.openPaymentRequest(request)
        runCurrent()

        assertEquals(request, assertIs<Sheet.Send>(sut.currentSheet.value).request)
        sut.hideSheet()
    }

    @Test
    fun `a request is marked shown once its sheet is on screen`() = test {
        val request = incomingRequest()
        stubDestinations { refuse("waiting_for_list") }
        sut.setIsAuthenticated(true)

        sut.openPaymentRequest(request)
        runCurrent()
        verifyBlocking(paymentRequestPresenter, never()) { markShown(any()) }
        sut.onSheetVisible(sut.currentSheet.value)
        runCurrent()

        verifyBlocking(paymentRequestPresenter) { markShown(request) }
        sut.hideSheet()
    }

    @Test
    fun `the first payment of a subscription is marked shown once its own review is on screen`() = test {
        val period = firstPeriod()
        val accepted = Sheet.Subscription(SubscriptionRoute.Review("subscription"))
        stubLightningScan(bolt11 = "lnbcrt1firstshown", amountSats = 2_000u)
        balanceState.value = BalanceState(maxSendLightningSats = 100_000u)
        lightningState.update { it.copy(nodeLifecycleState = NodeLifecycleState.Running) }
        val ways = CompletableDeferred<Unit>()
        whenever { paykitRequests.periodDestinations(any()) }.doSuspendableAnswer {
            ways.await()
            listOf(lightningDestination("lnbcrt1firstshown"))
        }
        sut.setIsAuthenticated(true)
        sut.showSheet(accepted)
        advanceUntilIdle()

        sut.openFirstPayment(PaykitFirstPayment(period, null), from = accepted)
        advanceUntilIdle()
        assertTrue(assertIs<Sheet.Send>(sut.currentSheet.value).isPreparing)
        sut.onSheetVisible(sut.currentSheet.value)
        advanceUntilIdle()
        verifyBlocking(paymentRequestPresenter, never()) { markShown(any()) }

        ways.complete(Unit)
        advanceUntilIdle()
        assertFalse(assertIs<Sheet.Send>(sut.currentSheet.value).isPreparing)
        sut.onSheetVisible(sut.currentSheet.value)
        advanceUntilIdle()
        verifyBlocking(paymentRequestPresenter) { markShown(period) }
    }

    @Test
    fun `a request opened by itself shows its review with the ways already read`() = test {
        val bolt11 = "lnbcrt1byitself"
        stubLightningScan(bolt11 = bolt11, amountSats = 2_000u)
        balanceState.value = BalanceState(maxSendLightningSats = 100_000u)
        lightningState.update { it.copy(nodeLifecycleState = NodeLifecycleState.Running) }
        sut.setIsAuthenticated(true)

        sut.openPaymentRequest(incomingRequest(), persistentListOf(), listOf(lightningDestination(bolt11)))
        advanceUntilIdle()

        val sheet = assertIs<Sheet.Send>(sut.currentSheet.value)
        assertEquals(SendRoute.Confirm, sheet.route)
        assertFalse(sheet.isPreparing)
        assertEquals(2_000uL, sut.sendUiState.value.amount)
        verifyBlocking(paykitRequests, never()) { destinations(any(), anyOrNull()) }
        verify(toastManager, never()).enqueue(any())
    }

    @Test
    fun `a request opened before the node runs waits for it, then is weighed against its channels`() = test {
        val bolt11 = "lnbcrt1earlyrequest"
        val nodeStarted = stubStartingNode(bolt11)

        val request = incomingRequest()
        openRequest(request, lightningDestination(bolt11), onchainDestination(2_000u))
        // Its review is on screen meanwhile, with the swipe loading.
        val waiting = assertIs<Sheet.Send>(sut.currentSheet.value)
        assertEquals(request, waiting.request)
        assertTrue(waiting.isPreparing)

        whenever(lightningRepo.canSend(any())).thenReturn(true)
        nodeStarted.complete(Unit)
        advanceUntilIdle()

        val sheet = assertIs<Sheet.Send>(sut.currentSheet.value)
        assertEquals(SendRoute.Confirm, sheet.route)
        assertFalse(sheet.isPreparing)
        assertEquals(SendMethod.LIGHTNING, sut.sendUiState.value.payMethod)
        verify(toastManager, never()).enqueue(any())
    }

    @Test
    fun `a request opened before spark is ready goes on once spark alone can pay it, once`() = test {
        val bolt11 = "lnbcrt1sparkalone"
        val nodeStarted = stubStartingNode(bolt11)
        openRequest(incomingRequest(), lightningDestination(bolt11), onchainDestination(2_000u))
        assertTrue(assertIs<Sheet.Send>(sut.currentSheet.value).isPreparing)
        assertTrue(sut.isSendWaitingForNode.value)

        whenever(lightningRepo.canSend(any())).thenReturn(true)
        whenever(lightningRepo.canSendWithSpark(any())).thenReturn(true)
        isSparkAloneReady.value = true
        advanceUntilIdle()

        val sheet = assertIs<Sheet.Send>(sut.currentSheet.value)
        val review = sut.sendUiState.value
        assertEquals(SendRoute.Confirm, sheet.route)
        assertFalse(sheet.isPreparing)
        assertFalse(sut.isSendWaitingForNode.value)
        assertEquals(SendMethod.LIGHTNING, review.payMethod)
        assertEquals(2_000uL, review.amount)
        verify(lightningRepo, atLeastOnce()).canPayWithSparkAlone(2_000u, bolt11)

        clearInvocations(coreService)
        nodeStarted.complete(Unit)
        (lightningRepo.lightningState as MutableStateFlow).update { runningAfterSync() }
        advanceUntilIdle()

        assertEquals(sheet, sut.currentSheet.value)
        assertEquals(review, sut.sendUiState.value)
        verifyBlocking(coreService, never()) { decode(any()) }
    }

    private fun runningAfterSync() = LightningState(
        nodeLifecycleState = NodeLifecycleState.Running,
        channels = persistentListOf(),
        lastSuccessfulSyncAt = 1L,
    )

    @Test
    fun `a request goes on once spark alone can pay it also after the node failed to start`() = test {
        val bolt11 = "lnbcrt1sparkalonefailed"
        stubFailedNode(bolt11)
        openRequest(incomingRequest(), lightningDestination(bolt11))
        assertTrue(assertIs<Sheet.Send>(sut.currentSheet.value).isPreparing)

        whenever(lightningRepo.canSend(any())).thenReturn(true)
        whenever(lightningRepo.canSendWithSpark(any())).thenReturn(true)
        isSparkAloneReady.value = true
        advanceUntilIdle()

        assertEquals(SendRoute.Confirm, assertIs<Sheet.Send>(sut.currentSheet.value).route)
        assertFalse(assertIs<Sheet.Send>(sut.currentSheet.value).isPreparing)
    }

    @Test
    fun `a request spark alone pays while the node comes up is paid once`() = test {
        val bolt11 = "lnbcrt1sparkalonepays"
        val nodeStarted = stubStartingNode(bolt11)
        whenever(lightningRepo.canSend(any())).thenReturn(true)
        whenever(lightningRepo.canSendWithSpark(any())).thenReturn(true)
        isSparkAloneReady.value = true
        val answer = CompletableDeferred<PaykitPayment>()
        whenever { payReviewedRequest() }.doSuspendableAnswer {
            it.getArgument<PaykitPaymentScreen>(3).onBegan("attempt")
            answer.await()
        }
        openRequest(incomingRequest(), lightningDestination(bolt11))

        confirmCurrentPayment()
        nodeStarted.complete(Unit)
        (lightningRepo.lightningState as MutableStateFlow).update { runningAfterSync() }
        advanceUntilIdle()
        answer.complete(PaykitPayment(PAID, paykitAttempt(PaykitMethodAttempt.Rail.LIGHTNING, paymentHash = "010203")))
        advanceUntilIdle()

        verifyBlocking(paykitRequests, times(1)) { payReviewedRequest() }
        assertEquals(2_000uL, paidPlan().amountSats)
        assertEquals(PaykitMethodAttempt.Rail.LIGHTNING, paidPlan().rail)
        verify(toastManager, never()).enqueue(any())
    }

    @Test
    fun `the swipe of a request spark alone pays asks about funds that left since its review`() = test {
        // As with a payment under an allowance.
        swipeAsFundsChange(onReview = 100_000uL, atSwipe = 2_100uL)

        assertEquals(SanityWarning.OVER_HALF_BALANCE, sut.sendUiState.value.showSanityWarningDialog)
        assertFalse(sut.sendUiState.value.shouldConfirmPay)
    }

    @Test
    fun `the swipe of a request spark alone pays counts funds that arrived since its review`() = test {
        swipeAsFundsChange(onReview = 2_100uL, atSwipe = 100_000uL)

        assertNull(sut.sendUiState.value.showSanityWarningDialog)
        assertTrue(sut.sendUiState.value.shouldConfirmPay)
    }

    private suspend fun TestScope.swipeAsFundsChange(onReview: ULong, atSwipe: ULong) {
        val bolt11 = "lnbcrt1sparkalonefunds"
        stubStartingNode(bolt11)
        whenever(lightningRepo.canSend(any())).thenReturn(true)
        whenever(lightningRepo.canSendWithSpark(any())).thenReturn(true)
        isSparkAloneReady.value = true
        // As the last run left it.
        balanceState.update { it.copy(maxSendLightningSats = 3_000u) }
        var sendableSats = onReview
        whenever(walletRepo.refreshMaxSendLightning()).thenAnswer {
            balanceState.updateAndGet { it.copy(maxSendLightningSats = sendableSats) }
        }
        openRequest(incomingRequest(), lightningDestination(bolt11))
        assertEquals(onReview, balanceState.value.maxSendLightningSats, "on the review")

        sendableSats = atSwipe
        swipeToPay()
        advanceUntilIdle()
    }

    @Test
    fun `the review of a request spark alone can pay never waits, also as the node comes up`() = test {
        val bolt11 = "lnbcrt1sparkalonereview"
        stubStartingNode(bolt11)
        whenever(lightningRepo.canSend(any())).thenReturn(true)
        whenever(lightningRepo.canSendWithSpark(any())).thenReturn(true)
        isSparkAloneReady.value = true
        openRequest(incomingRequest(), lightningDestination(bolt11))
        val answers = mutableListOf<Boolean>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { sut.isPaidBySparkAlone.toList(answers) }
        assertTrue(answers.last())
        answers.clear()

        // The sheet can still see the node as starting then.
        val node = lightningRepo.lightningState as MutableStateFlow
        node.update { runningAfterSync() }
        advanceUntilIdle()
        assertFalse(false in answers, "The review would be covered")

        node.update { LightningState(nodeLifecycleState = NodeLifecycleState.Stopped) }
        isSparkAloneReady.value = false
        advanceUntilIdle()
        assertFalse(sut.isPaidBySparkAlone.value)
    }

    @Test
    fun `a request that only spending could pay says without the node that it is too low`() = test {
        val invoice = lightningDestination("lnbcrt1short")
        stubShortSpending(invoice.payload)
        for (lightning in listOf(invoice, lnurlDestination(maxSats = 2_000u))) {
            openRequest(incomingRequest(), lightning)

            val sheet = assertIs<Sheet.Send>(sut.currentSheet.value)
            assertFalse(sheet.isPreparing, lightning.payload)
            assertEquals(SendRoute.Amount, sheet.route)
            assertFalse(sut.sendUiState.value.isAmountInputValid)
            assertFalse(sut.isSendWaitingForNode.value)
            assertTrue(sut.sendUiState.value.isRefusedWithoutNode, "The amount would be covered")
            verify(toastManager).enqueue(check { assertEquals("PaykitRouteBalanceToast", it.testTag) })
            clearInvocations(toastManager)
            sut.hideSheet()
            advanceUntilIdle()
        }
        verifyBlocking(paykitRequests, never()) { payReviewedRequest() }
    }

    @Test
    fun `a request waits for the node while something could still pay it`() = test {
        val lightning = lightningDestination("lnbcrt1maybe")
        usdtState.value = UsdtWalletState(balance = 0uL)
        val cases = mapOf<String, suspend () -> List<PaykitDestination>>(
            "Spending isn't known to be short" to {
                whenever(lightningRepo.isShortWithSparkAlone(any(), anyOrNull())).thenReturn(false)
                listOf(lightning)
            },
            "its LNURL doesn't take the amount" to { listOf(lnurlDestination(maxSats = 1_999u)) },
            "a transfer runs" to {
                whenever(transferRepo.activeTransfers).thenReturn(flowOf(listOf(activeTransfer())))
                listOf(lightning)
            },
            "it takes an address" to { listOf(lightning, onchainDestination(2_000u)) },
            "it takes USDT" to { listOf(lightning, usdtDestination(2_000_000u)) },
        )
        stubShortSpending(lightning.payload)
        for ((name, change) in cases) {
            whenever(lightningRepo.isShortWithSparkAlone(any(), anyOrNull())).thenReturn(true)
            whenever(transferRepo.activeTransfers).thenReturn(flowOf(emptyList()))
            val destinations = change()

            openRequest(incomingRequest(), *destinations.toTypedArray())

            assertTrue(assertIs<Sheet.Send>(sut.currentSheet.value, name).isPreparing, name)
            assertFalse(sut.sendUiState.value.isRefusedWithoutNode, name)
            verify(toastManager, never()).enqueue(any())
            sut.hideSheet()
            advanceUntilIdle()
        }
    }

    @Test
    fun `a request over an lnurl waits for the node also as spark gets to cover it`() = test {
        stubShortSpending("lnbcrt1covered")
        whenever(lightningRepo.isShortWithSparkAlone(any(), anyOrNull())).thenReturn(false)
        val lnurl = lnurlDestination(maxSats = 2_000u)
        openRequest(incomingRequest(), lnurl)
        assertTrue(assertIs<Sheet.Send>(sut.currentSheet.value).isPreparing)

        // It has no invoice yet that the node could be known not to have paid.
        whenever(lightningRepo.canSend(any())).thenReturn(true)
        whenever(lightningRepo.canSendWithSpark(any())).thenReturn(true)
        isSparkAloneReady.value = true
        advanceUntilIdle()
        assertTrue(assertIs<Sheet.Send>(sut.currentSheet.value).isPreparing)

        // Once Spark covers it from the start, only its swipe waits.
        sut.hideSheet()
        advanceUntilIdle()
        openRequest(incomingRequest(), lnurl)
        assertEquals(SendRoute.Confirm, assertIs<Sheet.Send>(sut.currentSheet.value).route)
        assertFalse(sut.sendUiState.value.isRefusedWithoutNode)
        verify(toastManager, never()).enqueue(any())
    }

    @Test
    fun `a request that waits as a transfer runs says that spending is too low once that is over`() = test {
        val lightning = lightningDestination("lnbcrt1transfer")
        val transfers = MutableStateFlow(listOf(activeTransfer()))
        stubShortSpending(lightning.payload)
        whenever(transferRepo.activeTransfers).thenReturn(transfers)
        openRequest(incomingRequest(), lightning)
        assertTrue(assertIs<Sheet.Send>(sut.currentSheet.value).isPreparing)

        transfers.value = emptyList()
        advanceUntilIdle()

        assertFalse(assertIs<Sheet.Send>(sut.currentSheet.value).isPreparing)
        assertTrue(sut.sendUiState.value.isRefusedWithoutNode)
        verify(toastManager).enqueue(check { assertEquals("PaykitRouteBalanceToast", it.testTag) })
    }

    @Test
    fun `transfers that can't be read keep a request waiting until they can be`() = test {
        val lightning = lightningDestination("lnbcrt1unreadable")
        stubShortSpending(lightning.payload)
        var isReadable = false
        whenever(transferRepo.activeTransfers).thenReturn(
            flow {
                if (!isReadable) error("locked")
                emit(emptyList())
            },
        )
        stubDestinations { listOf(lightning) }
        sut.setIsAuthenticated(true)
        sut.openPaymentRequest(incomingRequest())
        advanceTimeBy(1.minutes)
        assertTrue(assertIs<Sheet.Send>(sut.currentSheet.value).isPreparing)
        verify(toastManager, never()).enqueue(any())

        // Nothing else changes.
        isReadable = true
        advanceUntilIdle()

        assertFalse(assertIs<Sheet.Send>(sut.currentSheet.value).isPreparing)
        assertTrue(sut.sendUiState.value.isRefusedWithoutNode)
    }

    @Test
    fun `one failed read of the transfers doesn't keep a request waiting`() = test {
        val lightning = lightningDestination("lnbcrt1once")
        stubShortSpending(lightning.payload)
        whenever(lightningRepo.isShortWithSparkAlone(any(), anyOrNull())).thenReturn(false)
        val spark = MutableStateFlow(0)
        doReturn(spark.map {}).whenever(lightningRepo).sparkAloneChanges
        var failsNext = false
        whenever(transferRepo.activeTransfers).thenReturn(
            flow {
                if (failsNext) {
                    failsNext = false
                    error("locked")
                }
                emit(emptyList())
                awaitCancellation()
            },
        )
        openRequest(incomingRequest(), lightning)
        assertTrue(assertIs<Sheet.Send>(sut.currentSheet.value).isPreparing)

        // The only change there is.
        failsNext = true
        whenever(lightningRepo.isShortWithSparkAlone(any(), anyOrNull())).thenReturn(true)
        spark.value = 1
        advanceUntilIdle()

        assertFalse(failsNext)
        assertFalse(assertIs<Sheet.Send>(sut.currentSheet.value).isPreparing)
        assertTrue(sut.sendUiState.value.isRefusedWithoutNode)
    }

    @Test
    fun `a request waits for the node when money arrives as the transfers are read`() = test {
        val lightning = lightningDestination("lnbcrt1arrives")
        stubShortSpending(lightning.payload)
        var read = CompletableDeferred(Unit)
        whenever(transferRepo.activeTransfers).thenReturn(
            flow {
                read.await()
                emit(emptyList())
            },
        )
        // Asked between the two waits for the node. Nothing looks at Spark again after the second one.
        whenever(usdtRepo.shouldRefresh(any())).thenAnswer {
            read = CompletableDeferred()
            false
        }
        openRequest(incomingRequest(), lightning)
        assertFalse(read.isCompleted)

        whenever(lightningRepo.isShortWithSparkAlone(any(), anyOrNull())).thenReturn(false)
        read.complete(Unit)
        advanceUntilIdle()

        assertTrue(assertIs<Sheet.Send>(sut.currentSheet.value).isPreparing)
        assertFalse(sut.sendUiState.value.isRefusedWithoutNode)
        verify(toastManager, never()).enqueue(any())
    }

    @Test
    fun `a request refused without the node waits for none until it is opened again`() = test {
        val lightning = lightningDestination("lnbcrt1back")
        stubShortSpending(lightning.payload)
        openRequest(incomingRequest(), lightning)

        // The app was away, and Spark hasn't synced yet.
        whenever(lightningRepo.isShortWithSparkAlone(any(), anyOrNull())).thenReturn(false)
        val node = lightningRepo.lightningState as MutableStateFlow
        for (state in listOf(NodeLifecycleState.Stopped, NodeLifecycleState.Starting)) {
            node.update { it.copy(nodeLifecycleState = state) }
            advanceUntilIdle()
            assertTrue(sut.sendUiState.value.isRefusedWithoutNode, "$state")
        }
        sut.hideSheet()
        advanceUntilIdle()
        openRequest(incomingRequest(), lightning)
        assertTrue(assertIs<Sheet.Send>(sut.currentSheet.value).isPreparing)
        assertFalse(sut.sendUiState.value.isRefusedWithoutNode)

        // Spark received enough meanwhile.
        whenever(lightningRepo.canSend(any())).thenReturn(true)
        whenever(lightningRepo.canSendWithSpark(any())).thenReturn(true)
        isSparkAloneReady.value = true
        advanceUntilIdle()

        assertEquals(SendRoute.Confirm, assertIs<Sheet.Send>(sut.currentSheet.value).route)
        assertTrue(sut.sendUiState.value.isAmountInputValid)
        assertFalse(sut.sendUiState.value.isRefusedWithoutNode)
    }

    private fun activeTransfer() =
        TransferEntity("transfer", TransferType.TO_SPENDING, amountSats = 50_000L, createdAt = 1L)

    /** A wallet without a channel, whose node starts and whose Spark is known not to cover the 2,000 sats asked. */
    private suspend fun stubShortSpending(bolt11: String) {
        stubStartingNode(bolt11)
        balanceState.value = BalanceState(maxSendLightningSats = 1_000u)
        for (invoice in listOf(bolt11, null)) {
            whenever(lightningRepo.isShortWithSparkAlone(2_000u, invoice)).thenReturn(true)
        }
        whenever(transferRepo.activeTransfers).thenReturn(flowOf(emptyList()))
    }

    private suspend fun lnurlDestination(maxSats: ULong): PaykitDestination {
        val data = lnurlWithin(minSendable = 1_000uL, maxSendable = maxSats * 1_000u)
        whenever(coreService.decode(data.uri)).thenReturn(Scanner.LnurlPay(data))
        return paykitDestination(PaykitBitcoin.LIGHTNING_LNURL, data.uri, PaykitBitcoin.amount(2_000u))
    }

    @Test
    fun `a contact without a request waits for the node, whatever spark alone can pay`() = test {
        val bolt11 = "lnbcrt1sparkalonecontact"
        stubStartingNode(bolt11)
        isSparkAloneReady.value = true
        stubContactDestinations(private = { listOf(lightningDestination(bolt11)) })
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { sut.isPaidBySparkAlone.collect {} }
        sut.setIsAuthenticated(true)

        sut.openContactPayment(testPublicKey)
        advanceTimeBy(1.minutes)
        assertNull(sut.currentSheet.value)

        whenever(lightningRepo.canSend(any())).thenReturn(true)
        whenever(lightningRepo.canSendWithSpark(any())).thenReturn(true)
        sut.cancelContactPaymentOpening()
        sut.openContactPayment(testPublicKey)
        advanceUntilIdle()
        assertIs<Sheet.Send>(sut.currentSheet.value)
        assertFalse(sut.isPaidBySparkAlone.value)
    }

    @Test
    fun `a request opened before a started node's channels are published is weighed against them`() = test {
        for (isUsable in listOf(true, false)) {
            val bolt11 = "lnbcrt1juststarted$isUsable"
            clearInvocations(lightningRepo, toastManager)
            stubJustStartedNode(bolt11, justStartedChannel(sats = 5_000u, isUsable = isUsable))

            openRequest(incomingRequest(), lightningDestination(bolt11))

            val sheet = assertIs<Sheet.Send>(sut.currentSheet.value)
            assertEquals(SendRoute.Confirm, sheet.route, "usable: $isUsable")
            assertTrue(sut.sendUiState.value.isAmountInputValid)
            verify(toastManager, never()).enqueue(any())
            verify(lightningRepo, times(if (isUsable) 0 else 1)).waitForUsableChannels(true)
            sut.hideSheet()
            advanceUntilIdle()
        }
    }

    @Test
    fun `a request opened as the node gets to run is weighed against its channels`() = test {
        val bolt11 = "lnbcrt1runsmeanwhile"
        val state = stubJustStartedNode(bolt11, justStartedChannel(sats = 5_000u, isUsable = true))
        state.update { it.copy(nodeLifecycleState = NodeLifecycleState.Starting) }
        // It gets to run while they are read, which then found none.
        whenever(lightningRepo.refreshChannelsAndPeers(any())).doSuspendableAnswer {
            state.update { it.copy(nodeLifecycleState = NodeLifecycleState.Running) }
            Result.success(Unit)
        }
        whenever(lightningRepo.awaitPendingNodeStart()).doSuspendableAnswer {
            state.update { it.copy(nodeLifecycleState = NodeLifecycleState.Running) }
        }

        openRequest(incomingRequest(), lightningDestination(bolt11))

        assertEquals(SendRoute.Confirm, assertIs<Sheet.Send>(sut.currentSheet.value).route)
        assertTrue(sut.sendUiState.value.isAmountInputValid)
        verify(toastManager, never()).enqueue(any())
    }

    @Test
    fun `a request paid on-chain only waits for no channel whose peer dropped`() = test {
        val state = stubJustStartedNode("lnbcrt1unused", justStartedChannel(sats = 5_000u, isUsable = false))
        state.update {
            it.copy(channels = persistentListOf(justStartedChannel(sats = 5_000u, isUsable = true)))
        }

        openRequest(incomingRequest(), onchainDestination(2_000u))

        assertEquals(SendRoute.Confirm, assertIs<Sheet.Send>(sut.currentSheet.value).route)
        assertEquals(SendMethod.ONCHAIN, sut.sendUiState.value.payMethod)
        assertTrue(state.value.channels.single().isUsable, "The syncing screen would cover the review")
        verify(lightningRepo, never()).waitForUsableChannels(any())
    }

    @Test
    fun `a request no channel of a node that just started can pay is refused without a wait`() = test {
        for (channels in listOf(emptyList(), listOf(justStartedChannel(sats = 1_999u, isUsable = true)))) {
            val bolt11 = "lnbcrt1juststartedshort${channels.size}"
            clearInvocations(lightningRepo, toastManager)
            stubJustStartedNode(bolt11, *channels.toTypedArray())

            openRequest(incomingRequest(), lightningDestination(bolt11))

            assertEquals(SendRoute.Amount, assertIs<Sheet.Send>(sut.currentSheet.value).route, "$channels")
            verify(toastManager).enqueue(check { assertEquals("PaykitRouteBalanceToast", it.testTag) })
            verify(lightningRepo, never()).waitForUsableChannels(any())
            sut.hideSheet()
            advanceUntilIdle()
        }
    }

    @Test
    fun `a request opened after the node failed to start waits until it runs, then is weighed`() = test {
        val bolt11 = "lnbcrt1failednode"
        val state = stubFailedNode(bolt11)

        openRequest(incomingRequest(), lightningDestination(bolt11), onchainDestination(2_000u))
        assertTrue(assertIs<Sheet.Send>(sut.currentSheet.value).isPreparing, "Nothing tells yet what can pay it")
        verify(toastManager, never()).enqueue(any())

        whenever(lightningRepo.canSend(any())).thenReturn(true)
        state.update { it.copy(nodeLifecycleState = NodeLifecycleState.Running) }
        advanceUntilIdle()

        val sheet = assertIs<Sheet.Send>(sut.currentSheet.value)
        assertEquals(SendRoute.Confirm, sheet.route)
        assertFalse(sheet.isPreparing)
        assertEquals(SendMethod.LIGHTNING, sut.sendUiState.value.payMethod)
        verify(toastManager, never()).enqueue(any())
    }

    @Test
    fun `a request waits on when the node stops again before its channels are known`() = test {
        val bolt11 = "lnbcrt1stoppingnode"
        val state = stubFailedNode(bolt11)
        openRequest(incomingRequest(), lightningDestination(bolt11), onchainDestination(2_000u))
        var isStopping = true
        whenever(lightningRepo.waitForUsableChannels(any())).doSuspendableAnswer {
            if (isStopping) state.update { it.copy(nodeLifecycleState = NodeLifecycleState.Stopped) }
        }

        state.update { it.copy(nodeLifecycleState = NodeLifecycleState.Running) }
        advanceUntilIdle()
        assertTrue(assertIs<Sheet.Send>(sut.currentSheet.value).isPreparing, "Nothing tells yet what can pay it")

        isStopping = false
        whenever(lightningRepo.canSend(any())).thenReturn(true)
        state.update { it.copy(nodeLifecycleState = NodeLifecycleState.Running) }
        advanceUntilIdle()

        assertEquals(SendRoute.Confirm, assertIs<Sheet.Send>(sut.currentSheet.value).route)
        assertFalse(assertIs<Sheet.Send>(sut.currentSheet.value).isPreparing)
        assertEquals(SendMethod.LIGHTNING, sut.sendUiState.value.payMethod)
    }

    @Test
    fun `a dollar request that USDT covers opens on USDT though the node failed to start`() = test {
        val bolt11 = "lnbcrt1failednodeusdt"
        stubFailedNode(bolt11)
        usdtEnabled.value = true
        usdtState.value = UsdtWalletState(balance = 2_500_000uL)

        val dollars = incomingRequest(Amount("usd", "2.50"))
        openRequest(dollars, lightningDestination(bolt11), usdtDestination(2_500_000u))

        assertEquals(SendRoute.UsdtReview, assertIs<Sheet.Send>(sut.currentSheet.value).route)
        assertTrue(sut.sendUiState.value.paykitUsesUsdt)
    }

    @Test
    fun `closing a request that waits for a failed node ends the wait`() = test {
        val bolt11 = "lnbcrt1closedfailed"
        val state = stubFailedNode(bolt11)
        openRequest(incomingRequest(), lightningDestination(bolt11))
        assertTrue(assertIs<Sheet.Send>(sut.currentSheet.value).isPreparing)

        sut.hideSheet()
        state.update { it.copy(nodeLifecycleState = NodeLifecycleState.Running) }
        advanceUntilIdle()

        assertNull(sut.currentSheet.value)
        assertNull(sut.sendUiState.value.paykitRoute)
        verify(toastManager, never()).enqueue(any())
    }

    @Test
    fun `closing a request that waits for the node ends the wait`() = test {
        val bolt11 = "lnbcrt1closedrequest"
        val nodeStarted = stubStartingNode(bolt11)
        openRequest(incomingRequest(), lightningDestination(bolt11))
        assertTrue(sut.isSendWaitingForNode.value)

        sut.hideSheet()
        advanceUntilIdle()
        assertFalse(sut.isSendWaitingForNode.value)

        nodeStarted.complete(Unit)
        advanceUntilIdle()

        assertNull(sut.currentSheet.value)
        assertNull(sut.sendUiState.value.paykitRoute)
        verify(toastManager, never()).enqueue(any())
    }

    @Test
    fun `a contact picked before the node runs opens the amount once the node's channels are known`() = test {
        val bolt11 = "lnbcrt1earlycontact"
        val nodeStarted = stubStartingNode(bolt11)
        stubContactDestinations(private = { listOf(lightningDestination(bolt11), onchainDestination(1u)) })
        sut.setIsAuthenticated(true)
        sut.openContactPayment(testPublicKey)
        runCurrent()
        assertNull(sut.currentSheet.value)
        assertEquals(testPublicKey, sut.openingContact.value)

        whenever(lightningRepo.canSend(any())).thenReturn(true)
        nodeStarted.complete(Unit)
        advanceUntilIdle()

        assertEquals(SendRoute.Amount, assertIs<Sheet.Send>(sut.currentSheet.value).route)
        assertEquals(SendMethod.LIGHTNING, sut.sendUiState.value.payMethod)
    }

    @Test
    fun `a contact whose lnurl asks for more than Spark holds waits for the node's channels`() = test {
        val lnurl = limitedLnurlDestination()
        val nodeStarted = stubStartingNode("lnbcrt1unused")
        whenever(lightningRepo.canSendWithSpark(1u)).thenReturn(true)
        stubContactDestinations(private = { listOf(lnurl, onchainDestination(1u)) })
        sut.setIsAuthenticated(true)
        sut.openContactPayment(testPublicKey)
        runCurrent()
        assertNull(sut.currentSheet.value)

        whenever(lightningRepo.canSend(any())).thenReturn(true)
        nodeStarted.complete(Unit)
        advanceUntilIdle()

        assertEquals(SendRoute.Amount, assertIs<Sheet.Send>(sut.currentSheet.value).route)
        assertEquals(SendMethod.LIGHTNING, sut.sendUiState.value.payMethod)
    }

    @Test
    fun `leaving the screen a contact was picked on ends its wait for the node`() = test {
        val bolt11 = "lnbcrt1leftcontact"
        val nodeStarted = stubStartingNode(bolt11)
        stubContactDestinations(private = { listOf(lightningDestination(bolt11)) })
        sut.setIsAuthenticated(true)
        sut.openContactPayment(testPublicKey)
        advanceTimeBy(2.seconds)
        verify(toastManager).enqueue(check { assertEquals(AppViewModel.NODE_WAIT_TOAST_TAG, it.testTag) })

        sut.cancelContactPaymentOpening()
        advanceUntilIdle()
        assertNull(sut.openingContact.value)
        assertFalse(sut.isSendWaitingForNode.value)
        verify(toastManager).dismiss(check { assertEquals(AppViewModel.NODE_WAIT_TOAST_TAG, it.testTag) })

        nodeStarted.complete(Unit)
        advanceUntilIdle()
        assertNull(sut.currentSheet.value)
    }

    // A node still starting, without its channels, until what is returned completes. [isFirstRun] is since launch.
    private suspend fun stubStartingNode(bolt11: String, isFirstRun: Boolean = true): CompletableDeferred<Unit> {
        val nodeStarted = CompletableDeferred<Unit>()
        val state = MutableStateFlow(LightningState(nodeLifecycleState = NodeLifecycleState.Starting))
        stubLightningScan(bolt11 = bolt11, amountSats = 2_000u)
        balanceState.value = BalanceState(maxSendOnchainSats = 100_000u, maxSendLightningSats = 100_000u)
        whenever(lightningRepo.lightningState).thenReturn(state)
        whenever(lightningRepo.canSend(any())).thenReturn(false)
        suspend fun awaitStart() {
            nodeStarted.await()
            state.update { it.copy(nodeLifecycleState = NodeLifecycleState.Running) }
        }
        whenever(lightningRepo.isBeforeFirstNodeRun())
            .thenAnswer { isFirstRun && !state.value.nodeLifecycleState.isRunning() }
        // Stubbed this way round, as a second node in a test would else wait here for the first one's start.
        doSuspendableAnswer { awaitStart() }.whenever(lightningRepo).awaitFirstNodeRun()
        doSuspendableAnswer { awaitStart() }.whenever(lightningRepo).awaitPendingNodeStart()
        return nodeStarted
    }

    // A node that runs, whose [channels] show only once they are read, and then can send once they are waited for.
    private suspend fun stubJustStartedNode(
        bolt11: String,
        vararg channels: ChannelDetails,
    ): MutableStateFlow<LightningState> {
        val state = MutableStateFlow(LightningState(nodeLifecycleState = NodeLifecycleState.Running))
        val usable = channels.map { it.copy(isUsable = true) }.toImmutableList()
        stubLightningScan(bolt11 = bolt11, amountSats = 2_000u)
        balanceState.value = BalanceState(maxSendOnchainSats = 100_000u)
        whenever(lightningRepo.lightningState).thenReturn(state)
        whenever(lightningRepo.canSend(any()))
            .thenAnswer { state.value.channels.totalNextOutboundHtlcLimitSats() >= 2_000u }
        whenever(lightningRepo.refreshChannelsAndPeers(any())).doSuspendableAnswer {
            state.update { it.copy(channels = channels.toList().toImmutableList()) }
            it.getArgument<() -> Unit>(0).invoke()
            Result.success(Unit)
        }
        whenever(lightningRepo.waitForUsableChannels(true)).doSuspendableAnswer {
            state.update { it.copy(channels = usable) }
        }
        whenever(walletRepo.refreshMaxSendLightning()).thenAnswer {
            val sats = state.value.channels.totalNextOutboundHtlcLimitSats()
            balanceState.updateAndGet { it.copy(maxSendLightningSats = sats) }
        }
        return state
    }

    private fun justStartedChannel(sats: ULong, isUsable: Boolean) = createChannelDetails().copy(
        isChannelReady = true,
        isUsable = isUsable,
        nextOutboundHtlcLimitMsat = sats * 1_000u,
    )

    // A node whose start failed, with no other start coming, so nothing tells what the wallet can send.
    private suspend fun stubFailedNode(bolt11: String): MutableStateFlow<LightningState> {
        val failed = LightningState(nodeLifecycleState = NodeLifecycleState.ErrorStarting(AppError("unreachable")))
        val state = MutableStateFlow(failed)
        stubLightningScan(bolt11 = bolt11, amountSats = 2_000u)
        balanceState.value = BalanceState(maxSendOnchainSats = 100_000u, maxSendLightningSats = 100_000u)
        whenever(lightningRepo.lightningState).thenReturn(state)
        whenever(lightningRepo.canSend(any())).thenReturn(false)
        return state
    }

    @Test
    fun `a link opened while a request is prepared keeps its own payment`() = test {
        val bolt11 = "lnbcrt1slowrequest"

        assertLinkOutlivesPreparation(bolt11) {
            sut.openPaymentRequest(incomingRequest(), persistentListOf(), listOf(lightningDestination(bolt11)))
        }

        assertNull(assertIs<Sheet.Send>(sut.currentSheet.value).request)
    }

    @Test
    fun `a link opened while a contact's payment is prepared keeps its own payment`() = test {
        val bolt11 = "lnbcrt1slowcontact"
        stubContactDestinations(private = { listOf(lightningDestination(bolt11)) })

        assertLinkOutlivesPreparation(bolt11) { sut.openContactPayment(testPublicKey) }

        assertNull(sut.openingContact.value)
    }

    @Test
    fun `a link opened while a changed request is read again keeps its own payment`() = test {
        val bolt11 = "lnbcrt1slowchange"
        stubLightningScan("lnbcrt1before", 2_000u)
        balanceState.value = BalanceState(maxSendLightningSats = 100_000u)
        openRequest(incomingRequest(), lightningDestination("lnbcrt1before"))
        whenever { paykitRequests.destinations(any(), anyOrNull()) }.thenReturn(listOf(lightningDestination(bolt11)))
        whenever { payReviewedRequest() }
            .thenReturn(PaykitPayment(PaykitPayResult.Refused("destination_changed"), null))

        assertLinkOutlivesPreparation(bolt11) { confirmCurrentPayment() }
    }

    @Test
    fun `a link opened while a request waits for the USDT balance keeps its own payment`() = test {
        val link = stubOnchainAmountScan(amountSats = 10_000u)
        val refreshed = CompletableDeferred<Unit>()
        usdtEnabled.value = false
        whenever(usdtPreferences.setEnabled(true)).doSuspendableAnswer {
            usdtEnabled.value = true
            Result.success(Unit)
        }
        whenever(usdtRepo.shouldRefresh(any())).thenReturn(true)
        whenever { usdtRepo.refresh(any(), any()) }.doSuspendableAnswer {
            refreshed.await()
            Result.success(Unit)
        }
        whenever(lightningRepo.canSend(any())).thenReturn(true)
        balanceState.value = BalanceState(maxSendOnchainSats = 100_000u)
        openRequest(incomingRequest(PaykitUsdtProfile.amount(2_500_000u)), usdtDestination(2_500_000u))
        sut.confirmUsdtEnable()
        advanceUntilIdle()

        sut.handleDeeplinkIntent(Intent(Intent.ACTION_VIEW, link.toUri()))
        advanceUntilIdle()
        refreshed.complete(Unit)
        advanceUntilIdle()

        assertLinkOwnsSend()
    }

    @Test
    fun `a savings fee asked for an earlier payment never lands on a link opened meanwhile`() = test {
        for (late in listOf(Result.success(900uL), Result.failure(AppError("no fee")))) {
            val link = stubOnchainAmountScan(amountSats = 10_000u)
            val fee = CompletableDeferred<Result<ULong>>()
            whenever { lightningRepo.calculateTotalFeeAtRate(any(), any(), any(), anyOrNull()) }
                .thenReturn(Result.success(100uL))
            openRequest(incomingRequest(), onchainDestination(2_000u))
            whenever { lightningRepo.calculateTotalFeeAtRate(any(), eq(2_000uL), any(), anyOrNull()) }
                .doSuspendableAnswer { fee.await() }
            confirmCurrentPayment()
            sut.handleDeeplinkIntent(Intent(Intent.ACTION_VIEW, link.toUri()))
            advanceUntilIdle()
            clearInvocations(toastManager)
            val reviewed = sut.sendUiState.value

            fee.complete(late)
            advanceUntilIdle()

            assertLinkOwnsSend()
            assertEquals(reviewed.onchainFeeUi, sut.sendUiState.value.onchainFeeUi)
            verify(toastManager, never()).enqueue(any())
            verifyBlocking(paykitRequests, never()) { payReviewedRequest() }
        }
    }

    @Test
    fun `a balance picked for an earlier request never opens a review over the next one`() = test {
        val bolt11 = "lnbcrt1afterswitch"
        val quote = CompletableDeferred<PaykitSpendingQuote>()
        stubLightningScan(bolt11, 2_000u)
        balanceState.value = BalanceState(maxSendLightningSats = 100_000u)
        usdtState.value = UsdtWalletState(balance = 50_000_000u)
        whenever { paykitRails.spendingOnchainQuote(any(), any(), any(), any()) }.doSuspendableAnswer { quote.await() }
        openRequest(
            incomingRequest(Amount("usd", "10.00")),
            onchainDestination(10_000u),
            usdtDestination(10_000_000u),
        )
        assertTrue(sut.sendUiState.value.paykitUsesUsdt)
        sut.setSendEvent(SendEvent.PaymentMethodSelect(SendFundingSource.Spending))
        advanceUntilIdle()
        openRequest(incomingRequest(id = 2), lightningDestination(bolt11))

        sut.sendEffect.test {
            quote.complete(PaykitSpendingQuote.Fee(300u, swapProvider = null))
            advanceUntilIdle()
            expectNoEvents()
        }

        assertEquals(2_000uL, sut.sendUiState.value.amount)
    }

    @Test
    fun `an earlier payment's failure never opens its error over a link opened meanwhile`() = test {
        val attempt = paykitAttempt(PaykitMethodAttempt.Rail.LIGHTNING)
            .copy(failure = PaykitPaymentFailure.EARLIER_SEND_OPEN)
        val failed = PaykitPayResult.Outcome(PaymentOutcome.Failed("attempt", "message"))
        val tooLow = PaykitRailNotSent("too low", PaykitPaymentFailure.BELOW_MINIMUM, minimumSats = 5_000u)
        for (ending in listOf(Result.success(PaykitPayment(failed, attempt)), Result.failure(tooLow))) {
            val bolt11 = "lnbcrt1failedearlier"
            val link = stubOnchainAmountScan(amountSats = 10_000u)
            val answer = CompletableDeferred<Unit>()
            stubLightningScan(bolt11, 2_000u)
            balanceState.value = BalanceState(maxSendOnchainSats = 100_000u, maxSendLightningSats = 100_000u)
            openRequest(incomingRequest(), lightningDestination(bolt11))
            whenever { payReviewedRequest() }.doSuspendableAnswer { ending.getOrThrow() }
            whenever { lightningRepo.currentOnchainSendAttempt() }.doSuspendableAnswer {
                answer.await()
                null
            }
            whenever { formatMoneyValue(5_000u) }.doSuspendableAnswer {
                answer.await()
                "5 000"
            }
            confirmCurrentPayment()
            sut.handleDeeplinkIntent(Intent(Intent.ACTION_VIEW, link.toUri()))
            advanceUntilIdle()

            sut.sendEffect.test {
                answer.complete(Unit)
                advanceUntilIdle()
                expectNoEvents()
            }

            assertLinkOwnsSend()
        }
    }

    @Test
    fun `a failed hardware payment never opens its error over a link opened meanwhile`() = test {
        val link = stubOnchainAmountScan(amountSats = 10_000u)
        val answer = CompletableDeferred<PaykitPayment>()
        openRequestOnHardware(incomingRequest(PaykitBitcoin.amount(20_000u)), 20_000u)
        val signed = HwFundingSignedTx(signedTx, miningFeeSats = 250u, feeRate = 3u, totalSpent = 20_250u)
        whenever { payReviewedRequest() }.doSuspendableAnswer { answer.await() }
        val paid = async { sut.payRequestWithHardware(signed) }
        advanceUntilIdle()
        sut.handleDeeplinkIntent(Intent(Intent.ACTION_VIEW, link.toUri()))
        advanceUntilIdle()

        sut.sendEffect.test {
            val failed = PaykitPayResult.Outcome(PaymentOutcome.Failed("attempt", "message"))
            answer.complete(PaykitPayment(failed, paykitAttempt(PaykitMethodAttempt.Rail.ONCHAIN)))
            assertEquals(HwRequestPayment.Changed, paid.await())
            advanceUntilIdle()
            expectNoEvents()
        }

        assertLinkOwnsSend()
    }

    @Test
    fun `a hardware payment that ends after a link opened is told over the review of the link`() = test {
        whenever(context.getString(any())).thenReturn("text")
        val link = reviewAndGetLink()
        val signed = HwSendResult(HARDWARE_WALLET_ID, "txid", 1_000uL, session = sut.sendUiState.value.session)
        val told = toldByToasts()
        assertFalse(sut.tellReplacedHardwareSend(signed), "The send that signed it is on screen")
        assertFalse(sut.tellReplacedHardwareSend(signed.copy(session = null)), "Not signed for a send")
        assertEquals(emptyList(), told)
        openLink(link)

        assertTrue(sut.tellReplacedHardwareSend(signed))
        assertTrue(sut.tellReplacedHardwareSend(signed.copy(isPending = true)))

        assertEquals(listOf("SendSucceededToast", "SendPendingToast"), told)
        assertNull(sut.successSendUiState.value.paymentHashOrTxId)
    }

    @Test
    fun `a hardware payment gets the contact of its own send only`() = test {
        val other = PaykitPayment(PAID, paykitAttempt(PaykitMethodAttempt.Rail.ONCHAIN, txid = "txid"))
        whenever { payReviewedRequest() }.thenReturn(other)
        openRequestOnHardware(incomingRequest(PaykitBitcoin.amount(20_000u)), 20_000u)
        val session = sut.sendUiState.value.session
        val signed = HwFundingSignedTx(signedTx, miningFeeSats = 250u, feeRate = 3u, totalSpent = 20_250u)
        val txId = assertIs<HwRequestPayment.Sent>(sut.payRequestWithHardware(signed)).txId
        val next = incomingRequest(PaykitBitcoin.amount(30_000u), id = 2).copy(payee = OTHER_PUBLIC_KEY)
        openRequest(next, onchainDestination(30_000u))

        val paid = HwSendResult(HARDWARE_WALLET_ID, txId, 20_000uL, session = session)
        assertTrue(sut.tellReplacedHardwareSend(paid))
        assertTrue(sut.tellReplacedHardwareSend(paid.copy(txId = "without a contact")))
        advanceUntilIdle()

        verifyBlocking(activityRepo) {
            setContact(testPublicKey, txId, syncLdkPayments = false, walletId = HARDWARE_WALLET_ID)
        }
        verifyBlocking(activityRepo, times(1)) { setContact(any(), any(), any(), any()) }
    }

    @Test
    fun `a usdt payment goes on when a link takes the place of its review`() = test {
        val answer = CompletableDeferred<PaykitPayment>()
        var isPaid = false
        val link = stubOnchainAmountScan(amountSats = 10_000u)
        usdtState.value = UsdtWalletState(balance = 50_000_000u)
        openRequest(incomingRequest(PaykitUsdtProfile.amount(5_000_000u)), usdtDestination(5_000_000u))
        whenever { payReviewedRequest() }.doSuspendableAnswer { answer.await().also { isPaid = true } }
        val review = launch { sut.sendPaykitUsdt(usdtQuote(amount = 5_000_000u, maximumFee = 20u)) }
        advanceUntilIdle()

        sut.handleDeeplinkIntent(Intent(Intent.ACTION_VIEW, link.toUri()))
        review.cancelAndJoin()
        answer.complete(PaykitPayment(PaykitPayResult.Pending, paykitAttempt(PaykitMethodAttempt.Rail.USDT)))
        advanceUntilIdle()

        assertTrue(isPaid)
        assertLinkOwnsSend()
    }

    @Test
    fun `a usdt review pays nothing once a link took its place`() = test {
        val link = stubOnchainAmountScan(amountSats = 10_000u)
        usdtState.value = UsdtWalletState(balance = 50_000_000u)
        openRequest(incomingRequest(PaykitUsdtProfile.amount(5_000_000u)), usdtDestination(5_000_000u))
        sut.handleDeeplinkIntent(Intent(Intent.ACTION_VIEW, link.toUri()))
        advanceUntilIdle()

        val swipe = runCatching { sut.sendPaykitUsdt(usdtQuote(amount = 5_000_000u, maximumFee = 20u)) }

        assertIs<PaykitPaymentRefusedError>(swipe.exceptionOrNull())
        verifyBlocking(paykitRequests, never()) { payReviewedRequest() }
        assertLinkOwnsSend()
    }

    private suspend fun TestScope.assertLinkOutlivesPreparation(bolt11: String, prepare: suspend () -> Unit) {
        val link = stubOnchainAmountScan(amountSats = 10_000u)
        val decoded = CompletableDeferred<Unit>()
        whenever { coreService.decode(bolt11) }.doSuspendableAnswer {
            decoded.await()
            Scanner.Lightning(lightningInvoice(bolt11, 2_000u))
        }
        whenever(lightningRepo.canSend(any())).thenReturn(true)
        balanceState.value = BalanceState(maxSendOnchainSats = 100_000u, maxSendLightningSats = 100_000u)
        prepare()
        advanceUntilIdle()
        verifyBlocking(coreService) { decode(bolt11) }

        sut.handleDeeplinkIntent(Intent(Intent.ACTION_VIEW, link.toUri()))
        advanceUntilIdle()
        decoded.complete(Unit)
        advanceUntilIdle()

        assertLinkOwnsSend()
    }

    private fun assertLinkOwnsSend() {
        val state = sut.sendUiState.value
        assertEquals(
            listOf(REGTEST_ADDRESS, 10_000uL, SendMethod.ONCHAIN, null),
            listOf(state.address, state.amount, state.payMethod, state.decodedInvoice?.bolt11),
        )
        assertNull(state.paykitRoute)
        assertFalse(assertIs<Sheet.Send>(sut.currentSheet.value).isPreparing)
    }

    @Test
    fun `a request that ends while its review is open closes it with the reason`() = test {
        val bolt11 = "lnbcrt1endedrequest"
        val request = incomingRequest()
        stubLightningScan(bolt11 = bolt11, amountSats = 2_000u)
        balanceState.value = BalanceState(maxSendLightningSats = 100_000u)
        val ends = listOf(
            PaykitIncomingRequest.Status.EXPIRED to "PaymentRequestExpiredToast",
            PaykitIncomingRequest.Status.CANCELLED to "PaymentRequestUnavailableToast",
            PaykitIncomingRequest.Status.HANDLED_ELSEWHERE to "PaymentRequestPendingToast",
            // As by another phone or app of the user.
            PaykitIncomingRequest.Status.PAID to "AllowanceRequestPaidToast",
            // No longer listed at all.
            null to "PaymentRequestUnavailableToast",
        )
        var listed = { listOf(request) }
        var listedKeys: Set<String>? = null
        whenever { paykitRequests.incomingRequests() }.doSuspendableAnswer { listed() }
        whenever { paykitRequests.listedKeys() }.doSuspendableAnswer { listedKeys }
        for ((status, testTag) in ends) {
            clearInvocations(toastManager)
            listed = { listOf(request) }
            openRequest(request, lightningDestination(bolt11))
            requestChanges.emit(Unit)
            advanceUntilIdle()
            assertIs<Sheet.Send>(sut.currentSheet.value)

            listed = { throw PaykitWalletClosedError() }
            requestChanges.emit(Unit)
            advanceUntilIdle()
            assertIs<Sheet.Send>(sut.currentSheet.value, "A list that can't be read closes nothing")

            listedKeys = null
            listed = { emptyList() }
            requestChanges.emit(Unit)
            advanceUntilIdle()
            assertIs<Sheet.Send>(sut.currentSheet.value, "Paykit can't open some records, and one may be this one's")

            listedKeys = emptySet()
            listed = { listOfNotNull(status?.let { request.copy(status = it) }) }
            requestChanges.emit(Unit)
            advanceUntilIdle()

            assertNull(sut.currentSheet.value, "$status")
            verify(toastManager).enqueue(check { assertEquals(testTag, it.testTag) })
        }
    }

    @Test
    fun `a request counts as open to pay for as long as Send shows it on screen`() = test {
        val bolt11 = "lnbcrt1opentopay"
        stubLightningScan(bolt11 = bolt11, amountSats = 2_000u)
        balanceState.value = BalanceState(maxSendLightningSats = 100_000u)
        val activity = mock<Activity>()
        val app = CurrentActivity().also { it.onActivityStarted(activity) }
        App.currentActivity = app
        var isShownAtStart: Boolean? = null
        whenever { paykitRequests.whileOpen(any(), any(), any()) }.doSuspendableAnswer {
            // What follows the request asks this first, and ends at once when Send doesn't show it yet.
            isShownAtStart = it.getArgument<() -> Boolean>(2)()
        }
        openRequest(incomingRequest(), lightningDestination(bolt11))
        assertEquals(true, isShownAtStart)
        val onScreen = argumentCaptor<Flow<Boolean>>()
        val isShown = argumentCaptor<() -> Boolean>()
        verifyBlocking(paykitRequests) { whileOpen(eq(sut.currentSheet), onScreen.capture(), isShown.capture()) }
        assertTrue(isShown.firstValue())
        assertTrue(onScreen.firstValue.first())

        app.onActivityStopped(activity)
        assertFalse(onScreen.firstValue.first(), "The app left the screen")
        assertTrue(isShown.firstValue(), "Send still shows the request")

        sut.hideSheet()
        advanceUntilIdle()
        assertFalse(isShown.firstValue(), "Closed")
    }

    @Test
    fun `a billing period past its deadline closes its review as expired`() = test {
        val bolt11 = "lnbcrt1pastdeadline"
        val request = firstPeriod().copy(expiresAtMs = 1)
        stubLightningScan(bolt11 = bolt11, amountSats = 2_000u)
        balanceState.value = BalanceState(maxSendLightningSats = 100_000u)
        whenever { paykitRequests.periodDestinations(any()) }.thenReturn(listOf(lightningDestination(bolt11)))
        openRequest(request)
        assertFalse(assertIs<Sheet.Send>(sut.currentSheet.value).isPreparing)
        // Its subscription lists it as due no more, after its deadline.
        val subscription = request.copy(period = null, expiresAtMs = null)
        whenever { paykitRequests.recurringRequests() }.thenReturn(listOf(subscription))
        clearInvocations(toastManager)

        requestChanges.emit(Unit)
        advanceUntilIdle()
        // The presenter reports the same expiry, here after the review closed.
        expiredRequests.emit(listOf(request))
        advanceUntilIdle()

        assertNull(sut.currentSheet.value)
        verify(toastManager).enqueue(check { assertEquals("PaymentRequestExpiredToast", it.testTag) })
    }

    /** The list keeps it open, as its record may say that it was paid, but nobody can pay it any more. */
    @Test
    fun `a request past its deadline closes its review as expired also while its record can't be opened`() = test {
        val bolt11 = "lnbcrt1unreadpastdeadline"
        // Only the list tells of a deadline here, not the review's own request.
        val request = incomingRequest()
        stubLightningScan(bolt11 = bolt11, amountSats = 2_000u)
        balanceState.value = BalanceState(maxSendLightningSats = 100_000u)
        openRequest(request, lightningDestination(bolt11))
        val unread = request.copy(isUnread = true, mayBeBehind = true)
        whenever { paykitRequests.incomingRequests() }.thenReturn(listOf(unread))
        clearInvocations(toastManager)
        requestChanges.emit(Unit)
        advanceUntilIdle()
        assertIs<Sheet.Send>(sut.currentSheet.value)

        whenever { paykitRequests.incomingRequests() }.thenReturn(listOf(unread.copy(expiresAtMs = 1)))
        requestChanges.emit(Unit)
        advanceUntilIdle()

        assertNull(sut.currentSheet.value)
        verify(toastManager).enqueue(check { assertEquals("PaymentRequestExpiredToast", it.testTag) })
    }

    /** As in a wallet another phone goes on with, whose list no change completes any more. */
    @Test
    fun `a request closes its review at its deadline also while the wallet can't be read`() = test {
        readClock = { Instant.fromEpochMilliseconds(testScheduler.currentTime) }
        val bolt11 = "lnbcrt1unreadablewallet"
        val request = incomingRequest().copy(expiresAtMs = testScheduler.currentTime + 1.hours.inWholeMilliseconds)
        stubLightningScan(bolt11 = bolt11, amountSats = 2_000u)
        balanceState.value = BalanceState(maxSendLightningSats = 100_000u)
        stubDestinations { listOf(lightningDestination(bolt11)) }
        sut.setIsAuthenticated(true)
        sut.openPaymentRequest(request)
        advanceTimeBy(1.minutes)
        whenever { paykitRequests.incomingRequests() }.thenAnswer { throw PaykitWalletClosedError() }
        clearInvocations(toastManager)
        requestChanges.emit(Unit)
        advanceTimeBy(1.minutes)
        assertIs<Sheet.Send>(sut.currentSheet.value)

        advanceTimeBy(1.hours)

        assertNull(sut.currentSheet.value)
        verify(toastManager).enqueue(check { assertEquals("PaymentRequestExpiredToast", it.testTag) })
    }

    /** As behind another call of the wallet, which waits for its server. */
    @Test
    fun `a request closes its review soon after its deadline also while the list takes long`() = test {
        readClock = { Instant.fromEpochMilliseconds(testScheduler.currentTime) }
        val bolt11 = "lnbcrt1slowlist"
        val request = incomingRequest().copy(expiresAtMs = testScheduler.currentTime + 1.hours.inWholeMilliseconds)
        stubLightningScan(bolt11 = bolt11, amountSats = 2_000u)
        balanceState.value = BalanceState(maxSendLightningSats = 100_000u)
        stubDestinations { listOf(lightningDestination(bolt11)) }
        sut.setIsAuthenticated(true)
        sut.openPaymentRequest(request)
        advanceTimeBy(1.minutes)
        whenever { paykitRequests.incomingRequests() }.doSuspendableAnswer { awaitCancellation() }
        clearInvocations(toastManager)
        requestChanges.emit(Unit)
        advanceTimeBy(59.minutes)
        assertIs<Sheet.Send>(sut.currentSheet.value)
        verify(toastManager, never()).enqueue(any())

        advanceTimeBy(3.seconds)

        assertNull(sut.currentSheet.value)
        verify(toastManager).enqueue(check { assertEquals("PaymentRequestExpiredToast", it.testTag) })
    }

    @Test
    fun `a request closes its review at its deadline also after the clock was set back`() = test {
        var behind = Duration.ZERO
        readClock = { Instant.fromEpochMilliseconds(testScheduler.currentTime) - behind }
        val bolt11 = "lnbcrt1clocksetback"
        val request = incomingRequest().copy(expiresAtMs = testScheduler.currentTime + 1.hours.inWholeMilliseconds)
        stubLightningScan(bolt11 = bolt11, amountSats = 2_000u)
        balanceState.value = BalanceState(maxSendLightningSats = 100_000u)
        stubDestinations { listOf(lightningDestination(bolt11)) }
        sut.setIsAuthenticated(true)
        sut.openPaymentRequest(request)
        advanceTimeBy(1.minutes)
        whenever { paykitRequests.incomingRequests() }.thenAnswer { throw PaykitWalletClosedError() }
        clearInvocations(toastManager)

        behind = 10.minutes
        advanceTimeBy(1.hours)
        assertIs<Sheet.Send>(sut.currentSheet.value)
        verify(toastManager, never()).enqueue(any())

        advanceTimeBy(10.minutes)
        assertNull(sut.currentSheet.value)
        verify(toastManager).enqueue(check { assertEquals("PaymentRequestExpiredToast", it.testTag) })
    }

    @Test
    fun `an expiry the review told is told again only after a wipe`() = test {
        val bolt11 = "lnbcrt1toldexpiry"
        val request = incomingRequest()
        stubLightningScan(bolt11 = bolt11, amountSats = 2_000u)
        balanceState.value = BalanceState(maxSendLightningSats = 100_000u, maxSendOnchainSats = 100_000u)
        openRequest(request, lightningDestination(bolt11))
        whenever { payReviewedRequest() }.thenReturn(PaykitPayment(PaykitPayResult.Refused("deadline_passed"), null))
        confirmCurrentPayment()
        advanceUntilIdle()
        assertNull(sut.currentSheet.value)

        // A payment without a request that ends the same way is no reason to tell of the request again.
        openContact(private = { listOf(onchainDestination(1u)) })
        enterContactAmount(5_000u)
        whenever { payReviewedContact() }
            .thenReturn(PaykitPayment(PaykitPayResult.Refused("payment_time_outside"), null))
        confirmCurrentPayment()
        advanceUntilIdle()
        verifyBlocking(paykitRequests) { payReviewedContact() }
        clearInvocations(toastManager)
        expiredRequests.emit(listOf(request))
        advanceUntilIdle()
        verify(toastManager, never()).enqueue(any())

        // Nobody is signed in, so the wipe changes no sign-in.
        wipeState.value = WipeState.Running
        advanceUntilIdle()
        wipeState.value = WipeState.Idle
        advanceUntilIdle()
        expiredRequests.emit(listOf(request))
        advanceUntilIdle()
        verify(toastManager).enqueue(check { assertEquals("PaymentRequestExpiredToast", it.testTag) })
    }

    @Test
    fun `a review whose payment is being sent stays open past the request's expiry`() = test {
        val bolt11 = "lnbcrt1sending"
        val request = incomingRequest()
        stubLightningScan(bolt11 = bolt11, amountSats = 2_000u)
        balanceState.value = BalanceState(maxSendLightningSats = 100_000u)
        lightningState.update { it.copy(nodeLifecycleState = NodeLifecycleState.Running) }
        whenever(lightningRepo.canSend(any())).thenReturn(true)
        openRequest(request, lightningDestination(bolt11))
        val answer = CompletableDeferred<PaykitPayment>()
        whenever { payReviewedRequest() }.doSuspendableAnswer { answer.await() }
        confirmCurrentPayment()
        verifyBlocking(paykitRequests) { payReviewedRequest() }
        val expired = request.copy(status = PaykitIncomingRequest.Status.EXPIRED, expiresAtMs = 1)
        whenever { paykitRequests.incomingRequests() }.thenReturn(listOf(expired))
        clearInvocations(toastManager)

        requestChanges.emit(Unit)
        advanceUntilIdle()

        assertIs<Sheet.Send>(sut.currentSheet.value)
        verify(toastManager, never()).enqueue(any())
    }

    @Test
    fun `opening a request that is paid, or that an Allowance pays now, says so`() = test {
        whenever(context.getString(R.string.subscriptions__allowance_request_already_paid)).thenReturn("Paid")
        whenever(context.getString(R.string.subscriptions__allowance_payment_in_progress)).thenReturn("Being paid")
        val request = incomingRequest()
        val paid = request.copy(status = PaykitIncomingRequest.Status.PAID)
        val beingPaid = request.copy(status = PaykitIncomingRequest.Status.BEING_PAID)
        val answers = listOf(
            paid to ("AllowanceRequestPaidToast" to "Paid"),
            beingPaid.copy(awaitsAutomaticPayment = true) to ("AllowancePaymentInProgressToast" to "Being paid"),
            // Paid by hand, so the Allowance has no part in it.
            beingPaid to ("AllowanceRequestPaidToast" to "Paid"),
        )
        stubDestinations { refuse("already_paid") }
        sut.setIsAuthenticated(true)
        for ((current, answer) in answers) {
            clearInvocations(toastManager)
            whenever { paykitRequests.incomingRequests() }.thenReturn(listOf(current))

            sut.openPaymentRequest(request)
            advanceUntilIdle()

            assertNull(sut.currentSheet.value)
            verify(toastManager).enqueue(
                check { assertEquals(answer, it.testTag to it.title) }
            )
        }
    }

    @Test
    fun `tags picked on the request's details go with its payment`() = test {
        val bolt11 = "lnbcrt1taggedrequest"
        stubLightningScan(bolt11 = bolt11, amountSats = 2_000u)
        balanceState.value = BalanceState(maxSendLightningSats = 100_000u)
        stubDestinations { listOf(lightningDestination(bolt11)) }
        stubPaid(PaykitMethodAttempt.Rail.LIGHTNING, paymentHash = "010203")
        sut.setIsAuthenticated(true)

        sut.openPaymentRequest(incomingRequest(), persistentListOf("rent", "may"))
        advanceUntilIdle()
        assertEquals(listOf("rent", "may"), sut.sendUiState.value.selectedTags)
        confirmCurrentPayment()

        assertEquals(listOf("rent", "may"), paidPlan().tags)
    }

    @Test
    fun `opened request passes its note to the confirm sheet`() = test {
        val bolt11 = "lnbcrt1requestwithnote"
        stubLightningScan(bolt11 = bolt11, amountSats = 2_000u)
        balanceState.value = BalanceState(maxSendLightningSats = 100_000u)

        openRequest(incomingRequest().copy(note = "Lunch last week"), lightningDestination(bolt11))

        assertEquals("Lunch last week", sut.sendUiState.value.paymentRequestNote)
        assertTrue(sut.sendUiState.value.requestWarnings.isEmpty())
    }

    @Test
    fun `a request held after a restore says so on its confirmation and can be paid`() = test {
        val bolt11 = "lnbcrt1heldrequest"
        stubLightningScan(bolt11 = bolt11, amountSats = 2_000u)
        balanceState.value = BalanceState(maxSendLightningSats = 100_000u)

        openRequest(
            incomingRequest().copy(status = PaykitIncomingRequest.Status.HELD, held = mock<PaymentRefusal>()),
            lightningDestination(bolt11),
        )

        assertEquals(listOf(PaymentRequestWarning.HELD_AFTER_RESTORE), sut.sendUiState.value.requestWarnings)
        assertTrue(sut.sendUiState.value.canSwipeToPay())
    }

    @Test
    fun `a request from before the server lost the account says so on its confirmation`() = test {
        val shown = lightningDestination("lnbcrt1beforeloss").copy(confirmations = listOf(sinceLoss()))
        stubLightningScan(bolt11 = shown.payload, amountSats = 2_000u)
        balanceState.value = BalanceState(maxSendLightningSats = 100_000u)
        val request = incomingRequest().copy(status = PaykitIncomingRequest.Status.HELD)

        openRequest(request, shown)
        assertEquals(listOf(PaymentRequestWarning.BEFORE_LOSS), sut.sendUiState.value.requestWarnings)
        assertTrue(sut.sendUiState.value.canSwipeToPay())
        assertFalse(sut.sendUiState.value.shouldConfirmPay)

        openRequest(request.copy(held = mock<PaymentRefusal>()), shown)
        assertEquals(
            listOf(PaymentRequestWarning.HELD_AFTER_RESTORE, PaymentRequestWarning.BEFORE_LOSS),
            sut.sendUiState.value.requestWarnings,
        )
    }

    private fun sinceLoss() = mock<PaymentRefusal> { on { kind() } doReturn RefusalKind.MayBePaid(doubtSinceLoss) }

    @Test
    fun `payment request keeps its preparing sheet through backoff until ready`() = test {
        val request = incomingRequest()
        val bolt11 = "lnbcrt1updatedpaymentrequest"
        stubLightningScan(bolt11 = bolt11, amountSats = 2_000u)
        balanceState.value = BalanceState(maxSendLightningSats = 100_000u)
        var isListed = false
        stubDestinations { if (isListed) listOf(lightningDestination(bolt11)) else refuse("waiting_for_list") }
        sut.setIsAuthenticated(true)

        sut.openPaymentRequest(request)
        runCurrent()
        val preparingSheet = assertIs<Sheet.Send>(sut.currentSheet.value)
        assertTrue(preparingSheet.isPreparing)
        assertEquals(request, preparingSheet.request)
        verifyBlocking(paykitRequests) { destinations(any(), anyOrNull()) }

        advanceTimeBy(1.seconds)
        runCurrent()
        assertTrue(sut.currentSheet.value === preparingSheet)
        verifyBlocking(paykitRequests) { destinations(any(), anyOrNull()) }

        isListed = true
        advanceTimeBy(1.seconds)
        runCurrent()
        assertFalse(assertIs<Sheet.Send>(sut.currentSheet.value).isPreparing)
        // Only the word that it waits.
        verify(toastManager).enqueue(any())
    }

    @Test
    fun `a request asks again as soon as the wallet's requests change`() = test {
        val bolt11 = "lnbcrt1changedrequest"
        stubLightningScan(bolt11 = bolt11, amountSats = 2_000u)
        balanceState.value = BalanceState(maxSendLightningSats = 100_000u)
        var isListed = false
        stubDestinations { if (isListed) listOf(lightningDestination(bolt11)) else refuse("waiting_for_list") }
        sut.setIsAuthenticated(true)
        sut.openPaymentRequest(incomingRequest())
        runCurrent()

        isListed = true
        requestChanges.emit(Unit)
        runCurrent()

        assertFalse(assertIs<Sheet.Send>(sut.currentSheet.value).isPreparing)
    }

    @Test
    fun `explicit request becoming unavailable during backoff shows terminal feedback`() = test {
        var code = "waiting_for_list"
        stubDestinations { refuse(code) }
        sut.setIsAuthenticated(true)

        sut.openPaymentRequest(incomingRequest())
        runCurrent()
        code = "cancelled"
        advanceTimeBy(2.seconds)
        runCurrent()

        assertNull(sut.currentSheet.value)
        verifyBlocking(paykitRequests, times(2)) { destinations(any(), anyOrNull()) }
        val toasts = argumentCaptor<Toast>()
        verify(toastManager, times(2)).enqueue(toasts.capture())
        assertEquals("PaymentRequestUnavailableToast", toasts.lastValue.testTag)
    }

    @Test
    fun `a request whose payment details never come is not called gone`() = test {
        whenever(context.getString(R.string.wallet__payment_request)).thenReturn("Payment Request")
        whenever(context.getString(R.string.wallet__payment_request_waiting_for_details)).thenReturn("Waiting")
        whenever(context.getString(R.string.wallet__payment_request_refused)).thenReturn("Can't be paid right now")
        stubDestinations { refuse("waiting_for_list") }
        sut.setIsAuthenticated(true)

        sut.openPaymentRequest(incomingRequest())
        advanceTimeBy(30.seconds)
        runCurrent()

        assertNull(sut.currentSheet.value)
        verifyBlocking(paykitRequests, times(15)) { destinations(any(), anyOrNull()) }
        val toasts = argumentCaptor<Toast>()
        verify(toastManager, times(2)).enqueue(toasts.capture())
        val (waitingToast, terminalToast) = toasts.allValues
        assertEquals("Payment Request", waitingToast.title)
        assertEquals("Waiting", waitingToast.description)
        assertEquals("PaymentRequestRefusedToast", terminalToast.testTag)
        assertEquals("Payment Request", terminalToast.title)
        assertEquals("Can't be paid right now", terminalToast.description)
    }

    @Test
    fun `a request opened while the device clock is behind says so`() = test {
        whenever(context.getString(R.string.wallet__contact_pay_clock_behind)).thenReturn("Clock behind")
        stubDestinations { refuse("waiting_for_list_clock_behind") }
        sut.setIsAuthenticated(true)

        sut.openPaymentRequest(incomingRequest())
        advanceTimeBy(30.seconds)
        runCurrent()

        assertNull(sut.currentSheet.value)
        verifyBlocking(paykitRequests, times(15)) { destinations(any(), anyOrNull()) }
        val toasts = argumentCaptor<Toast>()
        verify(toastManager, times(2)).enqueue(toasts.capture())
        assertEquals(listOf("Clock behind", "Clock behind"), toasts.allValues.map { it.description })
    }

    @Test
    fun `a request with nowhere to pay it closes with the reason and can be opened again`() = test {
        val request = incomingRequest()
        var code = ""
        stubDestinations { refuse(code) }
        sut.setIsAuthenticated(true)
        val toasts = mapOf(
            // Still open, so its payee may name another way to pay it.
            "no_destination" to "PaymentRequestRefusedToast",
            "unsupported_endpoint" to "PaymentRequestRefusedToast",
            // Ended.
            "deadline_passed" to "PaymentRequestExpiredToast",
            "cancelled" to "PaymentRequestUnavailableToast",
            "rejected" to "PaymentRequestUnavailableToast",
            "already_paid" to "AllowanceRequestPaidToast",
        )
        for ((refused, testTag) in toasts) {
            clearInvocations(toastManager, paykitRequests)
            code = refused
            repeat(2) {
                sut.openPaymentRequest(request)
                advanceUntilIdle()

                assertNull(sut.currentSheet.value, code)
            }

            verifyBlocking(paykitRequests, times(2)) { destinations(any(), anyOrNull()) }
            verify(toastManager, times(2)).enqueue(check { assertEquals(testTag, it.testTag, code) })
        }
    }

    @Test
    fun `closing preparation keeps request pending and manual reopen available`() = test {
        val request = incomingRequest()
        val bolt11 = "lnbcrt1closedpreparation"
        val details = CompletableDeferred<List<PaykitDestination>>()
        stubLightningScan(bolt11, 2_000u)
        balanceState.value = BalanceState(maxSendLightningSats = 100_000u)
        whenever { paykitRequests.destinations(any(), anyOrNull()) }.doSuspendableAnswer { details.await() }
        sut.setIsAuthenticated(true)
        sut.openPaymentRequest(request)
        runCurrent()

        sut.hideSheet()
        runCurrent()
        details.complete(listOf(lightningDestination(bolt11)))
        advanceUntilIdle()

        assertNull(sut.currentSheet.value)
        verifyBlocking(coreService, never()) { decode(bolt11) }

        sut.openPaymentRequest(request)
        advanceUntilIdle()

        assertEquals(SendRoute.Confirm, assertIs<Sheet.Send>(sut.currentSheet.value).route)
    }

    @Test
    fun `a retried request keeps its tags`() = test {
        val bolt11 = "lnbcrt1retriedrequest"
        stubLightningScan(bolt11, 2_000u)
        balanceState.value = BalanceState(maxSendLightningSats = 100_000u)
        openRequest(incomingRequest(), lightningDestination(bolt11))
        sut.addTagToSelected("Lunch")

        sut.retryContactPayment()
        advanceUntilIdle()

        assertFalse(assertIs<Sheet.Send>(sut.currentSheet.value).isPreparing)
        assertEquals(listOf("Lunch"), sut.sendUiState.value.selectedTags)
        verifyBlocking(paykitRequests, times(2)) { destinations(any(), anyOrNull()) }
    }

    @Test
    fun `a subscription's first payment goes out by itself where its review was swiped, exactly as shown`() = test {
        val shown = lightningDestination("lnbcrt1firstpayment")
        val period = firstPeriod()
        openFirstPayment(period, shown)

        val sheet = assertIs<Sheet.Send>(sut.currentSheet.value)
        assertTrue(sheet.isFirstPayment)
        assertEquals(SendRoute.Confirm, sheet.route)
        verifyBlocking(paykitRequests, never()) { periodDestinations(any()) }
        assertTrue(sut.sendUiState.value.shouldAutomaticallyPay)
        startFirstPayment()
        assertTrue(sut.sendUiState.value.shouldConfirmPay)
        sut.setSendEvent(SendEvent.PayConfirmed)
        advanceUntilIdle()

        verifyBlocking(paykitRequests) { payPeriod(eq(period), any(), eq(shown), any()) }
    }

    @Test
    fun `a subscription's review stays on screen until its first payment takes its place`() = test {
        sut.setIsAuthenticated(true)
        val accepted = Sheet.Subscription(SubscriptionRoute.Review("subscription"))
        sut.showSheet(accepted)
        advanceUntilIdle()

        val payment = PaykitFirstPayment(firstPeriod(), listOf(lightningDestination("lnbcrt1inplace")))
        sut.openFirstPayment(payment, from = accepted)
        runCurrent()

        assertTrue(assertIs<Sheet.Send>(sut.currentSheet.value).isFirstPayment)
        sut.hideSheet()
    }

    @Test
    fun `a first payment goes out by itself only at the price its subscription said`() = test {
        val bolt11 = "lnbcrt1firstprice"
        val sats = lightningDestination(bolt11)
        val rated = mock<PaymentRefusal> { on { kind() } doReturn mock<RefusalKind.PricedByRate>() }
        val dollars = firstPeriod(Amount("usd", "5.00"))
        val fixed = RequestConversion.Fixed(listOf(ConversionRate("usdt", "1")))
        val usdtOnly = listOf(PaykitUsdtProfile.IDENTIFIER)
        val dollarsInUsdt = dollars.copy(acceptedEndpointIdentifiers = usdtOnly, conversion = fixed)
        val usdt = firstPeriod(PaykitUsdtProfile.amount(5_000_000u)).copy(acceptedEndpointIdentifiers = usdtOnly)
        val severalWays = usdtOnly + PaykitBitcoin.LIGHTNING_BOLT11
        usdtState.value = UsdtWalletState(balance = 10_000_000uL)
        val cases = listOf(
            Triple(firstPeriod(), sats, true),
            Triple(firstPeriod().copy(conversion = RequestConversion.PerPeriod), sats, false),
            Triple(firstPeriod(), sats.copy(confirmations = listOf(rated)), false),
            Triple(dollars, sats, false),
            Triple(dollarsInUsdt, usdtDestination(5_000_000u), true),
            Triple(dollarsInUsdt, usdtDestination(5_100_000u), false),
            Triple(dollarsInUsdt.copy(conversion = RequestConversion.PerPeriod), usdtDestination(5_000_000u), false),
            Triple(dollarsInUsdt.copy(acceptedEndpointIdentifiers = severalWays), usdtDestination(5_000_000u), false),
            Triple(usdt, usdtDestination(5_000_000u), true),
            Triple(usdt, usdtDestination(5_100_000u), false),
            Triple(usdt.copy(conversion = fixed), usdtDestination(5_000_000u), false),
            Triple(usdt.copy(acceptedEndpointIdentifiers = severalWays), usdtDestination(5_000_000u), false),
            Triple(usdt.copy(acceptedEndpointIdentifiers = emptyList()), usdtDestination(5_000_000u), false),
        )
        for ((period, way, isAutomatic) in cases) {
            openFirstPayment(period, way)

            assertTrue(sut.sendUiState.value.isInitialSubscriptionPayment)
            val case = "$way for ${period.amount}, ${period.conversion}, ${period.acceptedEndpointIdentifiers}"
            assertEquals(isAutomatic, sut.sendUiState.value.shouldAutomaticallyPay, case)
            // The USDT review takes the start itself.
            if (!sut.sendUiState.value.paykitUsesUsdt) {
                startFirstPayment()
                assertEquals(isAutomatic, sut.sendUiState.value.shouldConfirmPay, "$way")
            }
            sut.hideSheet()
            advanceUntilIdle()
        }
    }

    @Test
    fun `a first payment the balance doesn't cover never goes out by itself`() = test {
        openFirstPayment(firstPeriod(), lightningDestination("lnbcrt1firstshort"), spendable = 1_000u)

        assertEquals(SendRoute.Amount, assertIs<Sheet.Send>(sut.currentSheet.value).route)
        startFirstPayment()

        assertFalse(sut.sendUiState.value.shouldConfirmPay)
    }

    @Test
    fun `a first payment the balance covers only later waits for a swipe`() = test {
        openFirstPayment(firstPeriod(), lightningDestination("lnbcrt1firstlater"), spendable = 1_000u)
        balanceState.value = BalanceState(maxSendLightningSats = 100_000u)

        sut.sendEffect.test {
            sut.setSendEvent(SendEvent.AmountContinue)
            advanceUntilIdle()
            assertEquals(SendEffect.NavigateToConfirm, awaitItem())
        }
        startFirstPayment()

        assertTrue(sut.sendUiState.value.canSwipeToPay())
        assertFalse(sut.sendUiState.value.shouldConfirmPay)
    }

    @Test
    fun `a USDT review pays a subscription's first payment by itself once`() = test {
        usdtState.value = UsdtWalletState(balance = 10_000_000uL)
        val period = firstPeriod(PaykitUsdtProfile.amount(5_000_000u))
            .copy(acceptedEndpointIdentifiers = listOf(PaykitUsdtProfile.IDENTIFIER))
        openFirstPayment(period, usdtDestination(5_000_000u))
        assertEquals(SendRoute.UsdtReview, assertIs<Sheet.Send>(sut.currentSheet.value).route)

        assertTrue(sut.takeInitialSubscriptionPaymentStart())
        assertFalse(sut.takeInitialSubscriptionPaymentStart())
    }

    @Test
    fun `a first payment from Savings waits for a swipe without a fee, an amount it covers or coins`() = test {
        val automatic = SendUiState(
            address = REGTEST_ADDRESS,
            amount = 1_000u,
            payMethod = SendMethod.ONCHAIN,
            isAmountInputValid = true,
            isInitialSubscriptionPayment = true,
            initialSubscriptionPaymentAutoStartPending = true,
            selectedUtxos = persistentListOf(mock<SpendableUtxo>()),
            onchainFeeUi = OnchainFeeUi(sats = 141L),
        )
        balanceState.value = BalanceState(maxSendOnchainSats = 100_000u)
        val cases = listOf(
            automatic.copy(onchainFeeUi = OnchainFeeUi()),
            // The live maximum, read by the refresh it waited for, is below the amount.
            automatic.copy(isAmountInputValid = false),
            automatic.copy(selectedUtxos = null),
        )
        for (state in cases) {
            setSendState(state)
            startFirstPayment()

            assertTrue(sut.sendUiState.value.initialSubscriptionPaymentNeedsConfirmation)
            assertFalse(sut.sendUiState.value.shouldAutomaticallyPay)
            assertFalse(sut.sendUiState.value.shouldConfirmPay)
        }
    }

    @Test
    fun `a first payment from Savings goes out by itself once its fee and coins are known`() = test {
        stubSavingsCoin()
        openFirstPayment(firstPeriod(), onchainDestination(2_000u), savings = 100_000u)
        assertEquals(SendMethod.ONCHAIN, sut.sendUiState.value.payMethod)

        startFirstPayment()

        assertTrue(sut.sendUiState.value.shouldConfirmPay)
    }

    @Test
    fun `a first payment that reaches an address from Spending waits for a swipe over its fee`() = test {
        whenever { paykitRails.spendingOnchainQuote(any(), any(), any(), any()) }
            .thenReturn(PaykitSpendingQuote.Fee(300u, swapProvider = null))

        openFirstPayment(firstPeriod(), onchainDestination(2_000u))
        assertEquals(PaykitRouteUi.SpendingOnchain(300u), sut.sendUiState.value.spendingOnchain)
        startFirstPayment()

        assertEquals(SendRoute.Confirm, assertIs<Sheet.Send>(sut.currentSheet.value).route)
        assertTrue(sut.sendUiState.value.canSwipeToPay())
        assertFalse(sut.sendUiState.value.shouldAutomaticallyPay)
        assertFalse(sut.sendUiState.value.shouldConfirmPay)

        confirmCurrentPayment()

        verifyBlocking(paykitRequests) {
            payPeriod(any(), check { assertEquals(300uL, it.spendingFeeCapSats) }, any(), any())
        }
    }

    @Test
    fun `a first payment opened on a way that needs a swipe still needs it on another balance`() = test {
        whenever { paykitRails.spendingOnchainQuote(any(), any(), any(), any()) }
            .thenReturn(PaykitSpendingQuote.Fee(300u, swapProvider = null))
        stubSavingsCoin()
        openFirstPayment(firstPeriod(), onchainDestination(2_000u))
        balanceState.value = BalanceState(maxSendLightningSats = 100_000u, maxSendOnchainSats = 100_000u)

        sut.setSendEvent(SendEvent.PaymentMethodSelect(SendFundingSource.Savings))
        advanceUntilIdle()
        assertEquals(SendMethod.ONCHAIN, sut.sendUiState.value.payMethod)
        startFirstPayment()

        assertFalse(sut.sendUiState.value.shouldConfirmPay)
    }

    @Test
    fun `a first payment moved to a way that needs a swipe waits for it`() = test {
        whenever { paykitRails.spendingOnchainQuote(any(), any(), any(), any()) }
            .thenReturn(PaykitSpendingQuote.Fee(300u, swapProvider = null))
        openFirstPayment(firstPeriod(), onchainDestination(2_000u), savings = 100_000u)

        sut.setSendEvent(SendEvent.PaymentMethodSelect(SendFundingSource.Spending))
        advanceUntilIdle()
        assertNotNull(sut.sendUiState.value.spendingOnchain)
        startFirstPayment()

        assertFalse(sut.sendUiState.value.shouldConfirmPay)
    }

    @Test
    fun `a first payment moved to Savings waits for a swipe, though both balances cover it`() = test {
        stubSavingsCoin()
        val picks = listOf(
            { sut.setSendEvent(SendEvent.PaymentMethodSelect(SendFundingSource.Savings)) },
            { sut.setTransactionSpeed(TransactionSpeed.Fast) },
        )
        for (pick in picks) {
            val ways = arrayOf(lightningDestination("lnbcrt1firstmoved"), onchainDestination(2_000u))
            openFirstPayment(firstPeriod(), *ways, savings = 100_000u)
            assertEquals(SendMethod.LIGHTNING, sut.sendUiState.value.payMethod)
            assertTrue(sut.sendUiState.value.shouldAutomaticallyPay)

            pick()
            advanceUntilIdle()
            assertEquals(SendMethod.ONCHAIN, sut.sendUiState.value.payMethod)
            startFirstPayment()

            assertTrue(sut.sendUiState.value.canSwipeToPay())
            assertFalse(sut.sendUiState.value.shouldConfirmPay)
            sut.hideSheet()
            advanceUntilIdle()
        }
    }

    @Test
    fun `a first payment moved while it waits for its fee needs a swipe, also once moved back`() = test {
        stubSavingsCoin()
        var fee = CompletableDeferred(Result.success(141uL))
        whenever { lightningRepo.calculateTotalFeeAtRate(any(), any(), any(), anyOrNull()) }
            .doSuspendableAnswer { fee.await() }
        whenever { lightningRepo.calculateTotalFee(any(), anyOrNull(), any(), anyOrNull(), anyOrNull(), any()) }
            .doSuspendableAnswer { fee.await() }
        val select = { source: SendFundingSource -> sut.setSendEvent(SendEvent.PaymentMethodSelect(source)) }
        // Without automatic coins the start doesn't stop for the ones that a move to Spending clears.
        val cases = listOf(
            Triple(false, SendMethod.LIGHTNING) { select(SendFundingSource.Spending) },
            Triple(false, SendMethod.LIGHTNING) { sut.switchToLightning() },
            Triple(true, SendMethod.ONCHAIN) {
                sut.switchToLightning()
                select(SendFundingSource.Savings)
            },
        )
        for ((picksCoinsItself, method, move) in cases) {
            settingsData.value = settingsData.value.copy(coinSelectAuto = picksCoinsItself)
            val ways = arrayOf(lightningDestination("lnbcrt1firstwaiting"), onchainDestination(2_000u))
            openFirstPayment(firstPeriod(), *ways, spendable = 1_000u, savings = 100_000u)
            assertEquals(SendMethod.ONCHAIN, sut.sendUiState.value.payMethod)
            balanceState.value = BalanceState(maxSendLightningSats = 100_000u, maxSendOnchainSats = 100_000u)
            fee = CompletableDeferred()
            sut.setTransactionSpeed(TransactionSpeed.Fast)
            startFirstPayment()
            assertTrue(sut.sendUiState.value.onchainFeeUi.isLoading)
            assertFalse(sut.sendUiState.value.initialSubscriptionPaymentNeedsConfirmation)

            move()
            advanceUntilIdle()
            fee.complete(Result.success(141uL))
            advanceUntilIdle()

            assertEquals(method, sut.sendUiState.value.payMethod)
            assertTrue(sut.sendUiState.value.canSwipeToPay())
            assertFalse(sut.sendUiState.value.shouldConfirmPay)
            sut.hideSheet()
            advanceUntilIdle()
        }
    }

    @Test
    fun `a first payment moved to another balance and back before it is confirmed pays only by a swipe`() = test {
        stubSavingsCoin()
        val ways = arrayOf(lightningDestination("lnbcrt1firstback"), onchainDestination(2_000u))
        openFirstPayment(firstPeriod(), *ways, savings = 100_000u)
        startFirstPayment()
        assertTrue(sut.sendUiState.value.shouldConfirmPay)

        for (source in listOf(SendFundingSource.Savings, SendFundingSource.Spending)) {
            sut.setSendEvent(SendEvent.PaymentMethodSelect(source))
            advanceUntilIdle()
        }
        assertEquals(SendMethod.LIGHTNING, sut.sendUiState.value.payMethod)
        sut.sendEffect.test {
            sut.setSendEvent(SendEvent.PayConfirmed)
            advanceUntilIdle()
            assertEquals(SendEffect.ReviewAgain, expectMostRecentItem())
        }
        verifyBlocking(paykitRequests, never()) { payPeriod(any(), any(), any(), any()) }

        confirmCurrentPayment()

        verifyBlocking(paykitRequests) { payPeriod(any(), any(), any(), any()) }
    }

    @Test
    fun `a first payment moved to another balance and back while it is prepared pays only by a swipe`() = test {
        stubSavingsCoin()
        val ways = arrayOf(lightningDestination("lnbcrt1firstprepared"), onchainDestination(2_000u))
        openFirstPayment(firstPeriod(), *ways, spendable = 1_000u, savings = 100_000u)
        startFirstPayment()
        assertTrue(sut.sendUiState.value.shouldConfirmPay)
        balanceState.value = BalanceState(maxSendLightningSats = 100_000u, maxSendOnchainSats = 100_000u)
        val prepared = CompletableDeferred<Unit>()
        whenever { lightningRepo.currentOnchainSendAttempt() }.doSuspendableAnswer {
            prepared.await()
            null
        }

        sut.setSendEvent(SendEvent.PayConfirmed)
        advanceUntilIdle()
        for (source in listOf(SendFundingSource.Spending, SendFundingSource.Savings)) {
            sut.setSendEvent(SendEvent.PaymentMethodSelect(source))
            advanceUntilIdle()
        }
        assertEquals(SendMethod.ONCHAIN, sut.sendUiState.value.payMethod)
        sut.sendEffect.test {
            prepared.complete(Unit)
            advanceUntilIdle()
            assertEquals(SendEffect.ReviewAgain, expectMostRecentItem())
        }
        verifyBlocking(paykitRequests, never()) { payPeriod(any(), any(), any(), any()) }

        confirmCurrentPayment()

        verifyBlocking(paykitRequests) { payPeriod(any(), any(), any(), any()) }
    }

    @Test
    fun `a first payment signed on a hardware wallet waits for a swipe`() = test {
        stubSyncedSavings()
        hwWallets.value = persistentListOf(hardwareWallet(fundingBalanceSats = 50_000uL))
        whenever { hwWalletRepo.estimateFundingMiningFee(any(), any(), any(), any()) }.thenReturn(Result.success(250uL))
        whenever { hwWalletRepo.maxSpendableFunding(any(), any(), any()) }.thenReturn(Result.success(48_000uL))

        openFirstPayment(firstPeriod(), onchainDestination(2_000u), spendable = 0u, savings = 1_000u)
        startFirstPayment()

        assertEquals(HARDWARE_WALLET_ID, sut.sendUiState.value.hardwareWalletId)
        assertFalse(sut.sendUiState.value.shouldAutomaticallyPay)
        assertFalse(sut.sendUiState.value.shouldConfirmPay)
    }

    @Test
    fun `a first payment whose coins the user picks opens the picker by itself and waits for a swipe`() = test {
        settingsData.value = settingsData.value.copy(coinSelectAuto = false)
        openFirstPayment(firstPeriod(), onchainDestination(2_000u), savings = 100_000u)

        sut.sendEffect.test {
            startFirstPayment()
            assertEquals(SendEffect.NavigateToCoinSelection, expectMostRecentItem())
        }
        sut.setSendEvent(SendEvent.CoinSelectionContinue(listOf(SpendableUtxo(OutPoint("aa".repeat(32), 1u), 50_000u))))
        advanceUntilIdle()

        assertFalse(sut.sendUiState.value.shouldAutomaticallyPay)
        assertFalse(sut.sendUiState.value.shouldConfirmPay)
        verifyBlocking(paykitRequests, never()) { payPeriod(any(), any(), any(), any()) }

        confirmCurrentPayment()

        verifyBlocking(paykitRequests) { payPeriod(any(), any(), any(), any()) }
    }

    @Test
    fun `a first payment left at the PIN says that it wasn't sent, and is reviewed again on a retry`() = test {
        val shown = lightningDestination("lnbcrt1leftpin")
        whenever { paykitRequests.periodDestinations(any()) }.thenReturn(listOf(shown))
        openFirstPayment(firstPeriod(), shown)
        startFirstPayment()
        sut.setSendEvent(SendEvent.ClearPayConfirmation)

        sut.sendEffect.test {
            sut.setSendEvent(SendEvent.CancelInitialSubscriptionPayment)
            advanceUntilIdle()
            assertIs<SendEffect.NavigateToError>(expectMostRecentItem())
        }
        sut.retryContactPayment()
        advanceUntilIdle()

        assertFalse(assertIs<Sheet.Send>(sut.currentSheet.value).isFirstPayment)
        assertFalse(sut.sendUiState.value.isInitialSubscriptionPayment)
        startFirstPayment()
        assertFalse(sut.sendUiState.value.shouldConfirmPay)
        verifyBlocking(paykitRequests, never()) { payPeriod(any(), any(), any(), any()) }
    }

    @Test
    fun `a first payment that may be made already waits for a swipe over that warning`() = test {
        val shown = lightningDestination("lnbcrt1firstbeforeloss").copy(confirmations = listOf(sinceLoss()))

        openFirstPayment(firstPeriod(), shown)
        startFirstPayment()

        assertEquals(listOf(PaymentRequestWarning.PERIOD_BEFORE_LOSS), sut.sendUiState.value.requestWarnings)
        assertFalse(sut.sendUiState.value.isInitialSubscriptionPayment)
        assertTrue(sut.sendUiState.value.canSwipeToPay())
        assertFalse(sut.sendUiState.value.shouldConfirmPay)
        verifyBlocking(paykitRequests, never()) { payPeriod(any(), any(), any(), any()) }
    }

    @Test
    fun `a first payment its subscription couldn't show where it goes waits for a swipe over that`() = test {
        val found = lightningDestination("lnbcrt1firstunseen")
        whenever { paykitRequests.periodDestinations(any()) }.thenReturn(listOf(found))

        openFirstPayment(firstPeriod(), found, isKnown = false)
        startFirstPayment()

        assertEquals(SendRoute.Confirm, assertIs<Sheet.Send>(sut.currentSheet.value).route)
        assertFalse(sut.sendUiState.value.isInitialSubscriptionPayment)
        assertTrue(sut.sendUiState.value.canSwipeToPay())
        assertFalse(sut.sendUiState.value.shouldConfirmPay)
        verifyBlocking(paykitRequests, never()) { payPeriod(any(), any(), any(), any()) }
    }

    private fun firstPeriod(amount: Amount = PaykitBitcoin.amount(2_000u)) = incomingRequest(amount).copy(
        recurrence = SubscriptionFrequency.MONTHLY.recurrence(0L),
        period = BillingPeriod(startsAt = 0uL, endsAt = 31.days.inWholeMilliseconds.toULong()),
        isSubscribed = true,
    )

    private suspend fun TestScope.openFirstPayment(
        period: PaykitIncomingRequest,
        vararg shown: PaykitDestination,
        spendable: ULong = 100_000u,
        savings: ULong = 0u,
        isKnown: Boolean = true,
    ) {
        shown.filter { it.rail == PaykitMethodAttempt.Rail.LIGHTNING }
            .forEach { stubLightningScan(bolt11 = it.payload, amountSats = 2_000u) }
        balanceState.value = BalanceState(maxSendLightningSats = spendable, maxSendOnchainSats = savings)
        lightningState.update { it.copy(nodeLifecycleState = NodeLifecycleState.Running) }
        whenever { paykitRequests.payPeriod(any(), any(), any(), any()) }
            .thenReturn(PaykitPayment(PAID, paykitAttempt(PaykitMethodAttempt.Rail.LIGHTNING, paymentHash = "010203")))
        sut.setIsAuthenticated(true)
        val accepted = Sheet.Subscription(SubscriptionRoute.Review("subscription"))
        sut.showSheet(accepted)
        advanceUntilIdle()
        sut.openFirstPayment(PaykitFirstPayment(period, shown.toList().takeIf { isKnown }), from = accepted)
        advanceUntilIdle()
    }

    private suspend fun stubSavingsCoin() {
        val coin = SpendableUtxo(OutPoint("aa".repeat(32), 1u), 50_000u)
        whenever(lightningRepo.determineUtxosToSpend(any(), any())).thenReturn(listOf(coin))
    }

    private fun TestScope.startFirstPayment() {
        sut.setSendEvent(SendEvent.StartInitialSubscriptionPayment)
        advanceUntilIdle()
    }

    @Test
    fun `declining a USDT-only request releases the payment without a failure or retry`() = test {
        usdtEnabled.value = false
        runCurrent()
        openRequest(incomingRequest(PaykitUsdtProfile.amount(5_000_000u)), usdtDestination(5_000_000u))
        assertTrue(sut.showUsdtEnablePrompt)

        sut.dismissUsdtEnablePrompt()
        runCurrent()

        assertNull(sut.currentSheet.value)
        assertFalse(sut.showUsdtEnablePrompt)
        verify(toastManager, never()).enqueue(any())
    }

    @Test
    fun `dollar requests prefer USDT only when the quoted amount is covered`() = test {
        val cases = listOf(
            0uL to false,
            1_000_000uL to false,
            1_234_567uL to false,
            1_234_568uL to true,
            2_000_000uL to true,
        )
        for ((balance, expected) in cases) {
            usdtState.value = UsdtWalletState(balance = balance)
            openRequest(
                incomingRequest(Amount("usd", "1.00")),
                onchainDestination(1_000u),
                usdtDestination(1_234_568u),
            )
            assertEquals(expected, sut.sendUiState.value.paykitUsesUsdt, "balance $balance")
            sut.hideSheet()
            advanceUntilIdle()
        }
    }

    @Test
    fun `fixed dollar request opens confirmation whether or not USDT is enabled`() = test {
        for (enabled in listOf(false, true)) {
            usdtEnabled.value = enabled
            runCurrent()
            openRequest(
                incomingRequest(Amount("usd", "2.50")),
                onchainDestination(2_500u),
                usdtDestination(2_500_000u),
            )
            assertEquals(SendRoute.Confirm, assertIs<Sheet.Send>(sut.currentSheet.value).route)
            assertEquals(2_500uL, sut.sendUiState.value.amount)
            assertFalse(sut.sendUiState.value.canSwipeToPay())
            sut.hideSheet()
            advanceUntilIdle()
        }
    }

    @Test
    fun `a request in sats that takes only USDT is reviewed for the USDT its rate gives`() = test {
        usdtState.value = UsdtWalletState(balance = 1_500_000u)
        openRequest(incomingRequest(PaykitBitcoin.amount(1_500u)), usdtDestination(1_500_000u))

        assertEquals(SendRoute.UsdtReview, assertIs<Sheet.Send>(sut.currentSheet.value).route)
        assertTrue(sut.sendUiState.value.paykitUsesUsdt)
        assertEquals("1.50", sut.sendUiState.value.paykitAmount)
    }

    @Test
    fun `fixed USDT request without enough USDT opens amount`() = test {
        openRequest(incomingRequest(PaykitUsdtProfile.amount(5_000_000u)), usdtDestination(5_000_000u))

        assertEquals(SendRoute.Amount, assertIs<Sheet.Send>(sut.currentSheet.value).route)
        assertFalse(sut.sendUiState.value.isAmountInputValid)
    }

    @Test
    fun `fixed request switches asset on its confirmation instead of returning to amount`() = test {
        balanceState.value = BalanceState(maxSendOnchainSats = 100_000u)
        usdtState.value = UsdtWalletState(balance = 50_000_000u)
        openRequest(
            incomingRequest(Amount("usd", "10.00")),
            onchainDestination(10_000u),
            usdtDestination(10_000_000u),
        )
        assertEquals(SendRoute.UsdtReview, assertIs<Sheet.Send>(sut.currentSheet.value).route)
        assertTrue(sut.sendUiState.value.paykitUsesUsdt)
        assertTrue(sut.sendUiState.value.canSwitchConfirmFundingSource)

        sut.sendEffect.test {
            sut.setSendEvent(SendEvent.PaymentMethodSwitch)
            assertEquals(SendEffect.ShowPaykitConfirmation(SendRoute.Confirm), awaitItem())
            advanceUntilIdle()
            assertFalse(sut.sendUiState.value.paykitUsesUsdt)
            assertEquals(10_000uL, sut.sendUiState.value.amount)

            sut.setSendEvent(SendEvent.PaymentMethodSwitch)
            assertEquals(SendEffect.ShowPaykitConfirmation(SendRoute.UsdtReview), awaitItem())
            advanceUntilIdle()
            assertTrue(sut.sendUiState.value.paykitUsesUsdt)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `switching request payment methods updates the quoted amount`() = test {
        val bolt11 = "lnbcrt1quotedrequest"
        stubLightningScan(bolt11, 1_000u)
        balanceState.value = BalanceState(maxSendOnchainSats = 100_000u, maxSendLightningSats = 100_000u)
        openRequest(incomingRequest(), lightningDestination(bolt11, 1_000u), onchainDestination(4_000u))
        assertEquals(SendMethod.LIGHTNING, sut.sendUiState.value.payMethod)
        assertEquals(1_000uL, sut.sendUiState.value.amount)

        sut.setSendEvent(SendEvent.PaymentMethodSwitch)
        advanceUntilIdle()
        assertEquals(SendMethod.ONCHAIN, sut.sendUiState.value.payMethod)
        assertEquals(4_000uL, sut.sendUiState.value.amount)

        sut.setSendEvent(SendEvent.PaymentMethodSwitch)
        advanceUntilIdle()
        assertEquals(SendMethod.LIGHTNING, sut.sendUiState.value.payMethod)
        assertEquals(1_000uL, sut.sendUiState.value.amount)
    }

    @Test
    fun `an onchain request savings cannot cover goes to spending with the swipe on`() = test {
        balanceState.value = BalanceState(maxSendOnchainSats = 5_000u, maxSendLightningSats = 50_000u)
        whenever { paykitRails.spendingOnchainQuote(eq(REGTEST_ADDRESS), eq(20_000u), any(), any()) }
            .thenReturn(PaykitSpendingQuote.Fee(300u, swapProvider = null))

        openRequest(incomingRequest(PaykitBitcoin.amount(20_000u)), onchainDestination(20_000u))

        val state = sut.sendUiState.value
        assertEquals(SendMethod.LIGHTNING, state.payMethod)
        assertEquals(PaykitRouteUi.SpendingOnchain(feeSats = 300u), state.spendingOnchain)
        assertEquals(300L, state.lightningFeeSats)
        assertTrue(state.canSwipeToPay())
    }

    @Test
    fun `a request lightning can't pay keeps the on-chain fee over the invoice's estimate`() = test {
        val bolt11 = "lnbcrt1requestspark"
        stubLightningScan(bolt11, 2_000u)
        whenever(lightningRepo.canSend(any())).thenReturn(false)
        whenever(lightningRepo.estimateRoutingFees(any())).thenReturn(Result.success(7uL))
        balanceState.value = BalanceState(maxSendLightningSats = 100_000u)
        whenever { paykitRails.spendingOnchainQuote(eq(REGTEST_ADDRESS), eq(2_000u), any(), any()) }
            .thenReturn(PaykitSpendingQuote.Fee(300u, swapProvider = null))

        openRequest(incomingRequest(), lightningDestination(bolt11), onchainDestination(2_000u))

        assertNotNull(sut.sendUiState.value.spendingOnchain)
        assertEquals(300L, sut.sendUiState.value.lightningFeeSats)
    }

    @Test
    fun `spending that can't pay says why and leaves the swipe off`() = test {
        val cases = listOf(
            PaykitSpendingQuote.BalanceShort to "PaykitRouteBalanceToast",
            PaykitSpendingQuote.NoRoute to "PaykitRouteNoneToast",
            PaykitSpendingQuote.WithdrawalSettling to "PaykitRouteSettlingToast",
        )
        balanceState.value = BalanceState(maxSendLightningSats = 100_000u)
        for ((quote, testTag) in cases) {
            clearInvocations(toastManager)
            whenever { paykitRails.spendingOnchainQuote(any(), any(), any(), any()) }.thenReturn(quote)
            openRequest(incomingRequest(PaykitBitcoin.amount(9_000u)), onchainDestination(9_000u))

            verify(toastManager).enqueue(check { assertEquals(testTag, it.testTag) })
            assertFalse(sut.sendUiState.value.canSwipeToPay(), testTag)
            sut.hideSheet()
            advanceUntilIdle()
        }
    }

    @Test
    fun `a route that returns after its payment was dismissed never lands on the next payment`() = test {
        val quote = CompletableDeferred<PaykitSpendingQuote>()
        val bolt11 = "lnbcrt1nextrequest"
        stubLightningScan(bolt11, 2_000u)
        balanceState.value = BalanceState(maxSendLightningSats = 100_000u)
        whenever { paykitRails.spendingOnchainQuote(any(), any(), any(), any()) }.doSuspendableAnswer { quote.await() }
        openRequest(incomingRequest(PaykitBitcoin.amount(9_000u)), onchainDestination(9_000u))
        sut.hideSheet()
        advanceUntilIdle()
        openRequest(incomingRequest(id = 2), lightningDestination(bolt11))

        quote.complete(PaykitSpendingQuote.Fee(300u, swapProvider = null))
        advanceUntilIdle()

        assertNull(sut.sendUiState.value.spendingOnchain)
        assertEquals(2_000uL, sut.sendUiState.value.amount)
        assertTrue(sut.sendUiState.value.canSwipeToPay())
    }

    @Test
    fun `a source switch on confirmation reroutes a contact payment`() = test {
        balanceState.value = BalanceState(maxSendOnchainSats = 100_000u, maxSendLightningSats = 10_000u)
        whenever { paykitRails.spendingOnchainQuote(eq(REGTEST_ADDRESS), eq(2_000u), any(), any()) }
            .thenReturn(PaykitSpendingQuote.Fee(300u, swapProvider = "Provider"))
        openRequest(incomingRequest(), onchainDestination(2_000u))
        assertEquals(SendMethod.ONCHAIN, sut.sendUiState.value.payMethod)

        sut.setSendEvent(SendEvent.PaymentMethodSelect(SendFundingSource.Spending))
        advanceUntilIdle()

        assertEquals(PaykitRouteUi.SpendingOnchain(300u, "Provider"), sut.sendUiState.value.spendingOnchain)

        sut.setSendEvent(SendEvent.PaymentMethodSelect(SendFundingSource.Savings))
        advanceUntilIdle()

        assertNull(sut.sendUiState.value.spendingOnchain)
        assertEquals(SendMethod.ONCHAIN, sut.sendUiState.value.payMethod)
    }

    @Test
    fun `spending on-chain fees count in the payment warnings`() = test {
        balanceState.value = BalanceState(maxSendLightningSats = 100_000u)
        whenever { paykitRails.spendingOnchainQuote(eq(REGTEST_ADDRESS), eq(1_000u), any(), any()) }
            .thenReturn(PaykitSpendingQuote.Fee(1_000u, swapProvider = null))
        openRequest(incomingRequest(PaykitBitcoin.amount(1_000u)), onchainDestination(1_000u))

        swipeToPay()
        advanceUntilIdle()

        assertEquals(SanityWarning.FEE_OVER_HALF_VALUE, sut.sendUiState.value.showSanityWarningDialog)
    }

    @Test
    fun `duplicate payment request confirmation submits only once`() = test {
        val bolt11 = "lnbcrt1duplicateconfirmation"
        val finishPayment = CompletableDeferred<PaykitPayment>()
        stubLightningScan(bolt11, 2_000u)
        balanceState.value = BalanceState(maxSendLightningSats = 100_000u)
        openRequest(incomingRequest(), lightningDestination(bolt11))
        whenever { payReviewedRequest() }.doSuspendableAnswer { finishPayment.await() }

        sut.setSendEvent(SendEvent.PayConfirmed)
        runCurrent()
        sut.setSendEvent(SendEvent.PayConfirmed)
        advanceUntilIdle()
        finishPayment.complete(PaykitPayment(PAID, null))
        advanceUntilIdle()

        verifyBlocking(paykitRequests) { payReviewedRequest() }
    }

    @Test
    fun `a request on spending pays the reviewed endpoint with the picked tags`() = test {
        val bolt11 = "lnbcrt1spendingplan"
        val lightning = lightningDestination(bolt11)
        val request = incomingRequest()
        stubLightningScan(bolt11, 2_000u)
        balanceState.value = BalanceState(maxSendLightningSats = 100_000u, maxSendOnchainSats = 100_000u)
        openRequest(request, lightning, onchainDestination(2_000u))
        sut.addTagToSelected("rent")
        stubPaid(PaykitMethodAttempt.Rail.LIGHTNING, paymentHash = "010203")

        sut.sendEffect.test {
            confirmCurrentPayment()
            assertEquals(SendEffect.PaymentSuccess, expectMostRecentItem())
        }

        val plan = PaykitPaymentPlan(PaykitMethodAttempt.Rail.LIGHTNING, amountSats = 2_000u, tags = listOf("rent"))
        verifyBlocking(paykitRequests) { pay(argThat { id == request.id }, eq(plan), eq(lightning), any()) }
        assertEquals("010203", sut.successSendUiState.value.paymentHashOrTxId)
        assertEquals(NewTransactionSheetType.LIGHTNING, sut.successSendUiState.value.type)
    }

    @Test
    fun `a request on savings pays from the reviewed coins within the approved fee`() = test {
        val onchain = onchainDestination(2_000u)
        val request = incomingRequest()
        val coin = SpendableUtxo(OutPoint("aa".repeat(32), 1u), 50_000u)
        settingsData.value = settingsData.value.copy(coinSelectAuto = true)
        whenever(lightningRepo.determineUtxosToSpend(any(), any())).thenReturn(listOf(coin))
        balanceState.value = BalanceState(maxSendOnchainSats = 100_000u)
        openRequest(request, onchain)
        stubPaid(PaykitMethodAttempt.Rail.ONCHAIN, txid = "txid")

        sut.sendEffect.test {
            confirmCurrentPayment()
            assertEquals(SendEffect.PaymentSuccess, expectMostRecentItem())
        }

        val plan = PaykitPaymentPlan(
            rail = PaykitMethodAttempt.Rail.ONCHAIN,
            amountSats = 2_000u,
            satsPerVbyte = 2u,
            savingsFeeCapSats = 100u,
            coins = listOf(coin.outpoint),
        )
        verifyBlocking(paykitRequests) { pay(argThat { id == request.id }, eq(plan), eq(onchain), any()) }
        assertEquals("txid", sut.successSendUiState.value.paymentHashOrTxId)
        assertEquals(NewTransactionSheetType.ONCHAIN, sut.successSendUiState.value.type)
    }

    @Test
    fun `tags and the comment for an lnurl go with the payment`() = test {
        val lnurl = "lnurl1commented"
        val data = LnurlPayData(lnurl, "https://example.com/callback", 1_000uL, 9_000_000uL, "[]", 5u, false, null)
        whenever(coreService.decode(lnurl)).thenReturn(Scanner.LnurlPay(data))
        balanceState.value = BalanceState(maxSendLightningSats = 100_000u)
        whenever(lightningRepo.canSend(any())).thenReturn(true)
        val request = incomingRequest()
        val destination =
            paykitDestination(PaykitBitcoin.LIGHTNING_LNURL, lnurl, PaykitBitcoin.amount(2_000u))
        openRequest(request, destination)
        stubPaid(PaykitMethodAttempt.Rail.LIGHTNING, paymentHash = "010203")

        sut.addTagToSelected("coffee")
        sut.setSendEvent(commentChange("Thanks a lot"))
        advanceUntilIdle()
        confirmCurrentPayment()

        val plan = PaykitPaymentPlan(
            rail = PaykitMethodAttempt.Rail.LIGHTNING,
            amountSats = 2_000u,
            tags = listOf("coffee"),
            comment = "Thank",
        )
        verifyBlocking(paykitRequests) { pay(argThat { id == request.id }, eq(plan), eq(destination), any()) }
    }

    @Test
    fun `a request for a fraction of a sat goes by the exact limits of its lnurl`() = test {
        whenever(context.getString(R.string.wallet__lnurl_pay__error_min__description)).thenReturn("Min {amount}")
        whenever(context.getString(R.string.wallet__lnurl_pay__error_max__description)).thenReturn("Too much")
        whenever(formatMoneyValue(502uL)).thenReturn("502")
        balanceState.value = BalanceState(maxSendLightningSats = 100_000u)
        whenever(lightningRepo.canSend(any())).thenReturn(true)
        val price = Amount("btc", "0.000005005")
        for ((data, toast, limit) in listOf(
            Triple(lnurlWithin(1_000u, 500_499u), "LnurlPayAmountTooHighToast", "Too much"),
            Triple(lnurlWithin(501_001u, 900_000u), "LnurlPayAmountTooLowToast", "Min 502"),
            // It reads as the 501 sats asked for.
            Triple(lnurlWithin(500_501u, 900_000u), "LnurlPayAmountTooLowToast", null),
            Triple(lnurlWithin(500_500u, 500_500u), null, null),
        )) {
            whenever(coreService.decode(data.uri)).thenReturn(Scanner.LnurlPay(data))
            val destination = paykitDestination(PaykitBitcoin.LIGHTNING_LNURL, data.uri, price)
            clearInvocations(toastManager)
            openRequest(incomingRequest(price), destination)

            if (toast != null) {
                verify(toastManager).enqueue(check { assertEquals(toast to limit, it.testTag to it.description) })
                sut.hideSheet()
                advanceUntilIdle()
                continue
            }
            verify(toastManager, never()).enqueue(any())
            assertEquals(501uL, sut.sendUiState.value.amount)
            stubPaid(PaykitMethodAttempt.Rail.LIGHTNING, paymentHash = "010203")
            confirmCurrentPayment()
            verifyBlocking(paykitRequests) { pay(any(), any(), eq(destination), any()) }
        }
    }

    @Test
    fun `a request on savings asks for a new swipe when its fee went up`() = test {
        balanceState.value = BalanceState(maxSendOnchainSats = 100_000u)
        openRequest(incomingRequest(), onchainDestination(2_000u))
        whenever { lightningRepo.calculateTotalFeeAtRate(any(), any(), any(), anyOrNull()) }
            .thenReturn(Result.success(150uL))
        clearInvocations(toastManager)

        confirmCurrentPayment()

        verifyBlocking(paykitRequests, never()) { payReviewedRequest() }
        verify(toastManager).enqueue(any())
        assertEquals(150L, sut.sendUiState.value.onchainFeeUi.sats)

        stubPaid(PaykitMethodAttempt.Rail.ONCHAIN, txid = "txid")
        confirmCurrentPayment()

        verifyBlocking(paykitRequests) { payReviewedRequest() }
    }

    @Test
    fun `a request on savings is paid at the first swipe also when the wallet can't name its coins`() = test {
        val onchain = onchainDestination(2_000u)
        val onchainInfo = mock<IBtInfoOnchain>()
        val btInfo = mock<IBtInfo>()
        whenever(onchainInfo.feeRates).thenReturn(FeeRates(fast = 3u, mid = 2u, slow = 1u))
        whenever(btInfo.onchain).thenReturn(onchainInfo)
        whenever(blocktankRepo.blocktankState).thenReturn(MutableStateFlow(BlocktankState(info = btInfo)))
        balanceState.value = BalanceState(maxSendOnchainSats = 100_000u)
        whenever { lightningRepo.selectUtxosWithAlgorithm(any(), any(), any(), anyOrNull()) }
            .thenReturn(Result.failure(AppError("Insufficient funds")))
        whenever { lightningRepo.calculateTotalFeeAtRate(any(), any(), any(), anyOrNull()) }
            .thenReturn(Result.success(153uL))
        whenever { lightningRepo.calculateTotalFeeAtRate(eq(onchain.payload), any(), any(), anyOrNull()) }
            .thenReturn(Result.success(141uL))
        openRequest(incomingRequest(), onchain)
        assertEquals(141L, sut.sendUiState.value.onchainFeeUi.sats)
        assertNull(sut.sendUiState.value.onchainFeeUi.coins)
        stubPaid(PaykitMethodAttempt.Rail.ONCHAIN, txid = "txid")
        clearInvocations(toastManager)

        confirmCurrentPayment()

        assertEquals(141uL, paidPlan().savingsFeeCapSats)
        verify(toastManager, never()).enqueue(any())
    }

    @Test
    fun `a request whose payment isn't settled opens pending and is never shown as failed`() = test {
        val bolt11 = "lnbcrt1pendingrequest"
        stubLightningScan(bolt11, 2_000u)
        balanceState.value = BalanceState(maxSendLightningSats = 100_000u)
        openRequest(incomingRequest(), lightningDestination(bolt11))
        val attempt = paykitAttempt(PaykitMethodAttempt.Rail.LIGHTNING, paymentHash = "010203")
        whenever { payReviewedRequest() }.thenReturn(PaykitPayment(PaykitPayResult.Pending, attempt))

        sut.sendEffect.test {
            confirmCurrentPayment()
            assertEquals(
                SendEffect.NavigateToPending("010203", amount = 2_000L, observeResolution = true, isOnchain = false),
                expectMostRecentItem(),
            )
        }
        verify(pendingPaymentRepo).track("010203", "attempt", Toast.EarlierPayment(testPublicKey, 2_000u))
    }

    @Test
    fun `the end of a pending request is told by its open screen alone`() = test {
        for (isPaid in listOf(true, false)) {
            for (isEventFirst in listOf(true, false)) {
                assertEquals(emptyList(), endsTold(isPaid, isScreenOpen = true, isEventFirst = isEventFirst))
            }
        }
    }

    @Test
    fun `the end of a pending request whose screen was closed is told once`() = test {
        for (isEventFirst in listOf(true, false)) {
            assertEquals(
                listOf("PendingPaymentSucceededToast"),
                endsTold(isPaid = true, isScreenOpen = false, isEventFirst = isEventFirst),
            )
            assertEquals(
                listOf("PendingPaymentFailedToast"),
                endsTold(isPaid = false, isScreenOpen = false, isEventFirst = isEventFirst),
            )
        }
    }

    @Test
    fun `an end the app did not tell is still told`() = test {
        val pending = PendingPaymentRepo()
        val told = mutableListOf<String>()
        val effects = outcomeEffects(pending, told)
        pending.track("010203", "attempt")
        pending.resolve(PendingPaymentResolution.Failure("010203"))

        effects.apply(PaymentOutcome.Uncertain("attempt"), payment = null, attempt = null)
        effects.apply(PaymentOutcome.Failed("attempt", "no route"), payment = null, attempt = null)
        effects.apply(PaymentOutcome.Paid("attempt", null), payment = null, attempt = null)
        effects.apply(PaymentOutcome.Failed("another", "no route"), payment = null, attempt = null)

        assertEquals(listOf("NEEDS_CHECK", "PAID", "FAILED"), told)
    }

    /** The toasts, sheets and Paykit notices shown when a request's pending payment ends for node and Paykit. */
    private suspend fun TestScope.endsTold(
        isPaid: Boolean,
        isScreenOpen: Boolean,
        isEventFirst: Boolean,
    ): List<String> {
        val bolt11 = "lnbcrt1pendingrequest"
        val pending = PendingPaymentRepo()
        val told = mutableListOf<String>()
        whenever(context.getString(any())).thenReturn("text")
        sut.viewModelScope.cancel()
        sut = createViewModel(pendingPaymentRepo = pending)
        stubLightningScan(bolt11, 2_000u)
        balanceState.value = BalanceState(maxSendLightningSats = 100_000u)
        openRequest(incomingRequest(), lightningDestination(bolt11))
        val attempt = paykitAttempt(PaykitMethodAttempt.Rail.LIGHTNING, paymentHash = "010203")
        whenever { payReviewedRequest() }.thenReturn(PaykitPayment(PaykitPayResult.Pending, attempt))
        confirmCurrentPayment()
        if (isScreenOpen) pending.setActiveHash("010203") else sut.hideSheet()
        advanceUntilIdle()
        clearInvocations(toastManager)
        val notices = mutableListOf<Toast>()
        whenever(toastManager.enqueue(any())).thenAnswer { notices += it.getArgument<Toast>(0) }

        val event = if (isPaid) {
            Event.PaymentSuccessful("010203", "010203", paymentPreimage = null, feePaidMsat = null)
        } else {
            Event.PaymentFailed("010203", "010203", reason = null)
        }
        val outcome = if (isPaid) PaymentOutcome.Paid("attempt", null) else PaymentOutcome.Failed("attempt", "no route")
        if (isEventFirst) emitNodeEvent(event)
        advanceUntilIdle()
        outcomeEffects(pending, told).apply(outcome, payment = null, attempt = attempt)
        advanceUntilIdle()
        if (!isEventFirst) emitNodeEvent(event)
        advanceUntilIdle()

        notices.forEach {
            assertEquals(Toast.EarlierPayment(testPublicKey, 2_000u), it.earlierPayment)
            told += it.testTag.orEmpty()
        }
        assertNotNull(pending.consumeResolution("010203"), "The pending screen takes it")
        if (sut.transactionSheet.value != NewTransactionSheetDetails.EMPTY) told += "sheet"
        return told
    }

    @Test
    fun `the end of a payment nothing reports to its pending screen is told only once that is closed`() = test {
        val outcomes = listOf(PaymentOutcome.Paid("attempt", null), PaymentOutcome.Failed("attempt", "no route"))
        for (way in PendingWay.entries) {
            for (outcome in outcomes) {
                val name = if (outcome is PaymentOutcome.Paid) "PAID" else "FAILED"
                for (isOpen in listOf(true, false)) {
                    val pending = usePendingPayments()
                    val told = mutableListOf<String>()
                    openPending(way)
                    if (!isOpen) sut.hideSheet()

                    outcomeEffects(pending, told).apply(outcome, payment = null, attempt = null)

                    assertEquals(if (isOpen) emptyList() else listOf(name), told, "$way $name, open: $isOpen")
                    sut.hideSheet()
                    advanceUntilIdle()
                }
            }
        }
    }

    @Test
    fun `a pending on-chain payment shows how it ended, which isn't told again once it is closed`() = test {
        val pending = usePendingPayments()
        for (way in listOf(PendingWay.SAVINGS, PendingWay.HARDWARE)) {
            for (state in listOf(PaykitMethodAttempt.State.PAID, PaykitMethodAttempt.State.FAILED)) {
                val end = CompletableDeferred<PaykitMethodAttempt?>()
                whenever { paykitRequests.endOf("attempt") }.doSuspendableAnswer { end.await() }
                val txid = "$way $state"
                val case = "$way, $state"
                openPending(way)

                sut.sendEffect.test {
                    end.complete(paykitAttempt(PaykitMethodAttempt.Rail.ONCHAIN, txid = txid).copy(state = state))
                    advanceUntilIdle()
                    expectNoEvents()
                    sut.onPaymentResultShown(true)
                    if (state == PaykitMethodAttempt.State.PAID) {
                        assertEquals(SendEffect.PaymentSuccess, awaitItem(), case)
                    } else {
                        assertIs<SendEffect.NavigateToError>(awaitItem(), case)
                    }
                }
                if (state == PaykitMethodAttempt.State.PAID) {
                    val shown = sut.successSendUiState.value
                    assertEquals(NewTransactionSheetType.ONCHAIN to txid, shown.type to shown.paymentHashOrTxId, case)
                    assertEquals(HARDWARE_WALLET_ID.takeIf { way == PendingWay.HARDWARE }, shown.activityWalletId, case)
                }
                sut.onPaymentResultShown(false)
                sut.hideSheet()

                val notShown = if (state == PaykitMethodAttempt.State.PAID) "FAILED" else "PAID"
                assertEquals(listOf(notShown), toldPaidAndFailed(pending), case)
            }
        }
    }

    @Test
    fun `a payment that ends once its pending screen is closed opens nothing`() = test {
        for (way in listOf(PendingWay.SAVINGS, PendingWay.HARDWARE)) {
            val pending = usePendingPayments()
            val end = CompletableDeferred<PaykitMethodAttempt?>()
            whenever { paykitRequests.endOf("attempt") }.doSuspendableAnswer { end.await() }
            openPending(way)
            sut.onPaymentResultShown(true)
            sut.hideSheet()

            sut.sendEffect.test {
                end.complete(
                    paykitAttempt(PaykitMethodAttempt.Rail.ONCHAIN, txid = "$way")
                        .copy(state = PaykitMethodAttempt.State.PAID),
                )
                advanceUntilIdle()
                expectNoEvents()
            }

            assertEquals(listOf("FAILED", "PAID"), toldPaidAndFailed(pending), "$way")
        }
    }

    @Test
    fun `an end that Send closed on before its screen showed it is told then`() = test {
        val told = toldByToasts()
        for (way in PendingWay.entries) {
            for ((outcome, toast) in endToasts) {
                val pending = usePendingPayments()
                openPending(way)
                told.clear()

                outcomeEffects(pending, told).apply(outcome, payment = null, attempt = null)
                advanceUntilIdle()
                assertEquals(emptyList(), told, "$way, $outcome")
                sut.hideSheet()
                advanceUntilIdle()

                assertEquals(listOf(toast), told, "$way, $outcome")
            }
        }
    }

    @Test
    fun `an end that came while the payment was still being made is told once Send closes`() = test {
        val told = toldByToasts()
        for (way in PendingWay.entries) {
            for ((outcome, toast) in endToasts) {
                val pending = usePendingPayments()
                openPending(way) {
                    told.clear()
                    outcomeEffects(pending, told).apply(outcome, payment = null, attempt = null, isShown = true)
                }
                assertEquals(emptyList(), told, "$way, $outcome")
                sut.hideSheet()
                advanceUntilIdle()

                assertEquals(listOf(toast), told, "$way, $outcome")
            }
        }
    }

    @Test
    fun `an end that came while a lightning payment was still being made is shown by its pending screen`() = test {
        val bolt11 = "lnbcrt1endedearly"
        val told = toldByToasts()
        stubLightningScan(bolt11, 2_000u)
        balanceState.value = BalanceState(maxSendLightningSats = 100_000u)
        val attempt = paykitAttempt(PaykitMethodAttempt.Rail.LIGHTNING, paymentHash = "010203")
        for ((outcome, _) in endToasts) {
            val pending = usePendingPayments()
            whenever { payReviewedRequest() }.doSuspendableAnswer {
                told.clear()
                outcomeEffects(pending, told).apply(outcome, payment = null, attempt = attempt, isShown = true)
                PaykitPayment(PaykitPayResult.Pending, attempt)
            }
            openRequest(incomingRequest(), lightningDestination(bolt11))
            confirmCurrentPayment()
            advanceUntilIdle()

            val shown = pending.consumeResolution("010203")
            if (outcome is PaymentOutcome.Paid) {
                assertIs<PendingPaymentResolution.Success>(shown)
            } else {
                assertIs<PendingPaymentResolution.Failure>(shown)
            }
            sut.hideSheet()
            advanceUntilIdle()
            assertEquals(emptyList(), told, "$outcome")
        }
    }

    @Test
    fun `the end a payment answers with is told by its screen alone`() = test {
        val told = toldByToasts()
        for (way in PendingWay.entries) {
            for ((outcome, _) in endToasts) {
                val pending = usePendingPayments()
                openPending(way, PaykitPayResult.Outcome(outcome)) {
                    told.clear()
                    outcomeEffects(pending, told).apply(outcome, payment = null, attempt = null, isShown = true)
                }
                if (way == PendingWay.USDT && outcome is PaymentOutcome.Paid) {
                    showUsdtTransfer(UsdtTransferStatus.CONFIRMED)
                }
                sut.hideSheet()
                advanceUntilIdle()

                assertEquals(emptyList(), told, "$way, $outcome")
            }
        }
    }

    @Test
    fun `the end a payment answers with is told otherwise when Send closed just before`() = test {
        val told = toldByToasts()
        balanceState.value = BalanceState(maxSendOnchainSats = 100_000u)
        for ((outcome, toast) in endToasts) {
            val pending = usePendingPayments()
            whenever { payReviewedRequest() }.doSuspendableAnswer {
                told.clear()
                outcomeEffects(pending, told).apply(outcome, payment = null, attempt = null, isShown = true)
                sut.hideSheet()
                val attempt = paykitAttempt(PaykitMethodAttempt.Rail.ONCHAIN)
                PaykitPayment(PaykitPayResult.Outcome(outcome), attempt)
            }
            openRequest(incomingRequest(), onchainDestination(2_000u))
            confirmCurrentPayment()
            advanceUntilIdle()

            assertEquals(listOf(toast), told, "$outcome")
        }
    }

    @Test
    fun `a payment that was refused isn't told again as failed, but is once it went out after all`() = test {
        val told = toldByToasts()
        for (way in listOf(PendingWay.SAVINGS, PendingWay.HARDWARE, PendingWay.USDT)) {
            for (isEndFirst in listOf(true, false)) {
                val pending = usePendingPayments()
                val effects = outcomeEffects(pending, told)
                val failed = PaymentOutcome.Failed("attempt", "no route")
                openPending(way, PaykitPayResult.Refused("not_sent")) {
                    if (isEndFirst) effects.apply(failed, payment = null, attempt = null, isShown = true)
                }
                told.clear()
                if (!isEndFirst) effects.apply(failed, payment = null, attempt = null)
                sut.hideSheet()
                advanceUntilIdle()
                assertEquals(emptyList(), told, "$way, end first: $isEndFirst")

                effects.apply(PaymentOutcome.Paid("attempt", null), payment = null, attempt = null)
                assertEquals(listOf("PAID"), told, "$way, end first: $isEndFirst")
            }
        }
    }

    @Test
    fun `an end is told once when another sheet took the place of the one that would show it`() = test {
        val told = toldByToasts()
        for (way in PendingWay.entries) {
            for (isEndFirst in listOf(true, false)) {
                val pending = usePendingPayments()
                val end = PaymentOutcome.Failed("attempt", "no route")
                openPending(way)
                told.clear()

                if (isEndFirst) outcomeEffects(pending, told).apply(end, payment = null, attempt = null)
                sut.showSheet(Sheet.ConnectionClosed)
                advanceUntilIdle()
                if (!isEndFirst) outcomeEffects(pending, told).apply(end, payment = null, attempt = null)
                sut.hideSheet()
                advanceUntilIdle()

                val notice = if (isEndFirst) endToasts.getValue(end) else "FAILED"
                assertEquals(listOf(notice), told, "$way, end first: $isEndFirst")
            }
        }
    }

    @Test
    fun `a USDT payment that failed without a transfer shows the error in place of its review`() = test {
        val pending = usePendingPayments()
        val told = toldByToasts()
        for (transfer in listOf(null, UsdtTransferStatus.FAILED)) {
            val end = CompletableDeferred<PaykitMethodAttempt?>()
            whenever { paykitRequests.endOf("attempt") }.doSuspendableAnswer { end.await() }
            openPending(PendingWay.USDT)
            transfer?.let { showUsdtTransfer(it) }
            told.clear()

            sut.sendEffect.test {
                sut.onPaymentResultShown(true)
                end.complete(
                    paykitAttempt(PaykitMethodAttempt.Rail.USDT).copy(state = PaykitMethodAttempt.State.FAILED),
                )
                advanceUntilIdle()
                if (transfer == null) assertIs<SendEffect.NavigateToError>(awaitItem()) else expectNoEvents()
            }
            outcomeEffects(pending, told)
                .apply(PaymentOutcome.Failed("attempt", "expired"), payment = null, attempt = null)
            sut.onPaymentResultShown(false)
            sut.hideSheet()
            advanceUntilIdle()

            assertEquals(emptyList(), told, "Transfer: $transfer")
        }
    }

    @Test
    fun `a refused USDT payment opens no error over the next one`() = test {
        usePendingPayments()
        val failed = PaymentOutcome.Failed("attempt", "no funds")
        whenever { paykitRequests.endOf("attempt") }
            .thenReturn(paykitAttempt(PaykitMethodAttempt.Rail.USDT).copy(state = PaykitMethodAttempt.State.FAILED))
        openPending(PendingWay.USDT, PaykitPayResult.Outcome(failed))

        sut.sendEffect.test {
            val another = paykitAttempt(PaykitMethodAttempt.Rail.USDT).copy(attemptId = "another")
            whenever { payReviewedRequest() }.thenReturn(PaykitPayment(PaykitPayResult.Pending, another))
            sut.sendPaykitUsdt(usdtQuote(amount = 5_000_000u, maximumFee = 20u))
            sut.onPaymentResultShown(true)
            advanceUntilIdle()

            expectNoEvents()
        }
    }

    /** How a payment can end, with the message that tells it once its screen is gone. */
    private val endToasts: Map<PaymentOutcome, String> = mapOf(
        PaymentOutcome.Paid("attempt", null) to "PendingPaymentSucceededToast",
        PaymentOutcome.Failed("attempt", "no route") to "PendingPaymentFailedToast",
    )

    /** The test tags of the messages shown from now on. */
    private fun toldByToasts(): MutableList<String> {
        val told = mutableListOf<String>()
        whenever(toastManager.enqueue(any())).thenAnswer { told += it.getArgument<Toast>(0).testTag.orEmpty() }
        return told
    }

    private fun showUsdtTransfer(status: UsdtTransferStatus) {
        val transfer = mock<UsdtTransfer> {
            on { id } doReturn "quote"
            on { this.status } doReturn status
        }
        usdtState.update { it.copy(transfers = persistentListOf(transfer)) }
    }

    @Test
    fun `a USDT payment isn't told again once its screen showed how the transfer ended`() = test {
        val pending = usePendingPayments()
        val cases = mapOf(
            UsdtTransferStatus.PENDING to listOf("FAILED", "PAID"),
            UsdtTransferStatus.CONFIRMED to listOf("FAILED"),
            UsdtTransferStatus.FAILED to listOf("PAID"),
        )
        for ((status, told) in cases) {
            openPending(PendingWay.USDT)
            showUsdtTransfer(status)

            sut.hideSheet()

            assertEquals(told, toldPaidAndFailed(pending), "$status")
        }
    }

    /** Which of both ends the payment could have Paykit's notices tell. */
    private suspend fun toldPaidAndFailed(pending: PendingPaymentRepo): List<String> {
        val told = mutableListOf<String>()
        val effects = outcomeEffects(pending, told)
        effects.apply(PaymentOutcome.Failed("attempt", "no route"), payment = null, attempt = null)
        effects.apply(PaymentOutcome.Paid("attempt", null), payment = null, attempt = null)
        return told
    }

    private enum class PendingWay { SAVINGS, HARDWARE, USDT, UNKNOWN_INVOICE }

    private fun usePendingPayments(): PendingPaymentRepo {
        val pending = PendingPaymentRepo()
        whenever(context.getString(any())).thenReturn("text")
        sut.viewModelScope.cancel()
        sut = createViewModel(pendingPaymentRepo = pending)
        return pending
    }

    /**
     * Pays a request that Paykit doesn't know the end of yet, unless [result] says it, and that nothing but Paykit
     * tells the app of.
     */
    private suspend fun TestScope.openPending(
        way: PendingWay,
        result: PaykitPayResult = PaykitPayResult.Pending,
        whilePaying: suspend () -> Unit = {},
    ) {
        val rail = when (way) {
            PendingWay.SAVINGS, PendingWay.HARDWARE -> PaykitMethodAttempt.Rail.ONCHAIN
            PendingWay.USDT -> PaykitMethodAttempt.Rail.USDT
            PendingWay.UNKNOWN_INVOICE -> PaykitMethodAttempt.Rail.LIGHTNING
        }
        whenever { payReviewedRequest() }.doSuspendableAnswer {
            whilePaying()
            PaykitPayment(result, paykitAttempt(rail))
        }
        when (way) {
            PendingWay.SAVINGS -> {
                balanceState.value = BalanceState(maxSendOnchainSats = 100_000u)
                openRequest(incomingRequest(), onchainDestination(2_000u))
                confirmCurrentPayment()
            }

            PendingWay.HARDWARE -> {
                openRequestOnHardware(incomingRequest(PaykitBitcoin.amount(20_000u)), 20_000u)
                val signed = HwFundingSignedTx(signedTx, miningFeeSats = 250u, feeRate = 3u, totalSpent = 20_250u)
                val payment = sut.payRequestWithHardware(signed)
                if (result is PaykitPayResult.Pending) assertIs<HwRequestPayment.Sent>(payment)
            }

            PendingWay.USDT -> {
                usdtState.value = UsdtWalletState(balance = 50_000_000u)
                openRequest(incomingRequest(PaykitUsdtProfile.amount(5_000_000u)), usdtDestination(5_000_000u))
                val quote = usdtQuote(amount = 5_000_000u, maximumFee = 20u)
                val payment = runCatching { sut.sendPaykitUsdt(quote) }
                if (result is PaykitPayResult.Pending) payment.getOrThrow()
            }

            PendingWay.UNKNOWN_INVOICE -> {
                val bolt11 = "lnbcrt1unknowninvoice"
                stubLightningScan(bolt11, 2_000u)
                balanceState.value = BalanceState(maxSendLightningSats = 100_000u)
                openRequest(incomingRequest(), lightningDestination(bolt11))
                confirmCurrentPayment()
            }
        }
        // A refusal closes the review with its message.
        if (result !is PaykitPayResult.Refused) assertIs<Sheet.Send>(sut.currentSheet.value)
        advanceUntilIdle()
    }

    private fun outcomeEffects(pending: PendingPaymentRepo, told: MutableList<String>) = PaykitAppOutcomeEffects(
        checks = mock(),
        linkContact = { _, _ -> },
        notify = { notice, _ -> told += notice.name },
        isToldByApp = pending::tellsEnd,
    )

    @Test
    fun `a request paid while the wallet stopped shows as paid or pending, never as an error`() = test {
        val bolt11 = "lnbcrt1stoppedwallet"
        stubLightningScan(bolt11, 2_000u)
        balanceState.value = BalanceState(maxSendLightningSats = 100_000u)
        val attempt = paykitAttempt(PaykitMethodAttempt.Rail.LIGHTNING, paymentHash = "010203")

        openRequest(incomingRequest(), lightningDestination(bolt11))
        val pending = PaykitPayResult.Outcome(PaymentOutcome.Pending("attempt"))
        whenever { payReviewedRequest() }.thenReturn(PaykitPayment(pending, attempt))
        sut.sendEffect.test {
            confirmCurrentPayment()
            assertIs<SendEffect.NavigateToPending>(expectMostRecentItem())
        }
        sut.hideSheet()
        advanceUntilIdle()

        openRequest(incomingRequest(), lightningDestination(bolt11))
        val paid = PaykitPayResult.Outcome(PaymentOutcome.PaidUnreported("attempt"))
        whenever { payReviewedRequest() }.thenReturn(PaykitPayment(paid, attempt))
        confirmCurrentPayment()

        assertEquals("010203", sut.successSendUiState.value.paymentHashOrTxId)
        verify(toastManager, never()).enqueue(any())
    }

    @Test
    fun `a request Paykit refuses to pay says why and stays unpaid`() = test {
        val bolt11 = "lnbcrt1refusedpayment"
        stubLightningScan(bolt11, 2_000u)
        balanceState.value = BalanceState(maxSendLightningSats = 100_000u)
        val toasts = mapOf(
            // By this phone's clock too, before Paykit records anything.
            "deadline_passed" to "PaymentRequestExpiredToast",
            "message_too_large" to "PaymentRequestRefusedToast",
            "endpoint_reused" to "PaymentRequestRefusedToast",
            // Its payee names nowhere this wallet can pay it now, and may do so later.
            "no_destination" to "PaymentRequestRefusedToast",
            "unsupported_endpoint" to "PaymentRequestRefusedToast",
            // As by its payee or by another phone of the user meanwhile.
            "cancelled" to "PaymentRequestUnavailableToast",
            "rejected" to "PaymentRequestUnavailableToast",
        )
        for ((code, testTag) in toasts) {
            clearInvocations(toastManager)
            openRequest(incomingRequest(), lightningDestination(bolt11))
            whenever { payReviewedRequest() }.thenReturn(PaykitPayment(PaykitPayResult.Refused(code), null))

            confirmCurrentPayment()
            advanceUntilIdle()

            verify(toastManager).enqueue(check { assertEquals(testTag, it.testTag, code) })
            assertNull(sut.currentSheet.value, code)
        }
    }

    // Paykit takes the payee's waiting messages in only as the payment begins.
    @Test
    fun `a request its payee canceled ends as gone however it is paid`() = test {
        whenever(context.getString(any())).thenReturn("text")
        val canceled = PaykitPayResult.Refused("cancelled")
        for (way in PendingWay.entries) {
            clearInvocations(toastManager)

            openPending(way, canceled)

            verify(toastManager).enqueue(check { assertEquals("PaymentRequestUnavailableToast", it.testTag, "$way") })
            assertNull(sut.currentSheet.value, "$way")
        }
    }

    @Test
    fun `a subscription canceled before its first payment goes out ends as gone`() = test {
        openFirstPayment(firstPeriod(), lightningDestination("lnbcrt1firstcanceled"))
        whenever { paykitRequests.payPeriod(any(), any(), any(), any()) }
            .thenReturn(PaykitPayment(PaykitPayResult.Refused("cancelled"), null))

        startFirstPayment()
        sut.setSendEvent(SendEvent.PayConfirmed)
        advanceUntilIdle()

        verifyBlocking(paykitRequests, times(1)) { payPeriod(any(), any(), any(), any()) }
        verify(toastManager).enqueue(check { assertEquals("PaymentRequestUnavailableToast", it.testTag) })
        assertNull(sut.currentSheet.value)
    }

    @Test
    fun `a request whose payment failed opens the error with a retry`() = test {
        val bolt11 = "lnbcrt1failedrequest"
        stubLightningScan(bolt11, 2_000u)
        balanceState.value = BalanceState(maxSendLightningSats = 100_000u)
        openRequest(incomingRequest(), lightningDestination(bolt11))
        val failed = PaykitPayResult.Outcome(PaymentOutcome.Failed("attempt", "message"))
        val attempt = paykitAttempt(PaykitMethodAttempt.Rail.LIGHTNING, paymentHash = "010203")
            .copy(failure = PaykitPaymentFailure.INVOICE_EXPIRED)
        whenever { payReviewedRequest() }.thenReturn(PaykitPayment(failed, attempt))
        whenever(context.getString(R.string.other__scan__error__expired)).thenReturn("Invoice expired")

        sut.sendEffect.test {
            confirmCurrentPayment()
            val effect = assertIs<SendEffect.NavigateToError>(expectMostRecentItem())
            assertEquals("Invoice expired", effect.failure.message)
        }
    }

    @Test
    fun `a failed request tried again when nothing is left is never looked up at its payee's public details`() = test {
        val bolt11 = "lnbcrt1nothingleft"
        val shown = lightningDestination(bolt11)
        stubLightningScan(bolt11, 2_000u)
        balanceState.value = BalanceState(maxSendLightningSats = 100_000u)
        whenever { paykitRequests.contactDestinations(any(), any(), any(), any()) }.thenReturn(listOf(shown))
        val failed = PaykitPayResult.Outcome(PaymentOutcome.Failed("attempt", "message"))
        whenever { payReviewedRequest() }.thenReturn(PaykitPayment(failed, null))
        for (code in listOf("waiting_for_list", "no_destination", "unsupported_endpoint")) {
            clearInvocations(toastManager)
            openRequest(incomingRequest(), shown)
            sut.sendEffect.test {
                confirmCurrentPayment()
                assertIs<SendEffect.NavigateToError>(expectMostRecentItem())
            }

            stubDestinations { refuse(code) }
            sut.retryContactPayment()
            advanceUntilIdle()

            assertNull(sut.currentSheet.value, code)
            val toasts = argumentCaptor<Toast>()
            verify(toastManager, atLeastOnce()).enqueue(toasts.capture())
            assertEquals("PaymentRequestRefusedToast", toasts.lastValue.testTag, code)
        }
        verifyBlocking(paykitRequests, never()) { contactDestinations(any(), any(), any(), any()) }
        verifyBlocking(paykitRequests, never()) { payContact(any(), any(), any(), any()) }
    }

    @Test
    fun `a request whose endpoint takes less says why and is paid the next way on a retry`() = test {
        val bolt11 = "lnbcrt1refusedamount"
        stubLightningScan(bolt11, 2_000u)
        balanceState.value = BalanceState(maxSendLightningSats = 100_000u, maxSendOnchainSats = 100_000u)
        val onchain = onchainDestination(2_000u)
        openRequest(incomingRequest(), lightningDestination(bolt11), onchain)
        val refusal = PaykitRailNotSent("too low", PaykitPaymentFailure.BELOW_MINIMUM, minimumSats = 5_000u)
        whenever { payReviewedRequest() }.doSuspendableAnswer { throw refusal }
        whenever(context.getString(R.string.wallet__lnurl_pay__error_min__description)).thenReturn("At least {amount}")
        whenever { formatMoneyValue(5_000u) }.thenReturn("5 000")

        sut.sendEffect.test {
            confirmCurrentPayment()
            val effect = assertIs<SendEffect.NavigateToError>(expectMostRecentItem())
            assertEquals("At least 5 000", effect.failure.message)
        }

        stubDestinations { listOf(onchain) }
        sut.retryContactPayment()
        advanceUntilIdle()
        assertEquals(SendMethod.ONCHAIN, sut.sendUiState.value.payMethod)
        stubPaid(PaykitMethodAttempt.Rail.ONCHAIN, txid = "txid")
        confirmCurrentPayment()

        verifyBlocking(paykitRequests) { pay(any(), check { assertEquals(it.rail, onchain.rail) }, eq(onchain), any()) }
    }

    @Test
    fun `a request something may have paid already is pending, never not sent and never payable again`() = test {
        val bolt11 = "lnbcrt1maybepaid"
        stubLightningScan(bolt11, 2_000u)
        balanceState.value = BalanceState(maxSendLightningSats = 100_000u)
        openRequest(incomingRequest(), lightningDestination(bolt11))
        whenever { payReviewedRequest() }.thenReturn(PaykitPayment(PaykitPayResult.MayBePaid, null))

        sut.sendEffect.test {
            confirmCurrentPayment()
            assertEquals(
                SendEffect.NavigateToPending("", amount = 2_000L, observeResolution = false, isOnchain = false),
                expectMostRecentItem(),
            )
        }
        sut.setSendEvent(SendEvent.PayConfirmed)
        advanceUntilIdle()

        verifyBlocking(paykitRequests) { payReviewedRequest() }
        verify(toastManager, never()).enqueue(any())
    }

    @Test
    fun `a request on lightning ends the same when Paykit throws its refusal`() = test {
        val bolt11 = "lnbcrt1thrownrefusal"
        stubLightningScan(bolt11, 2_000u)
        balanceState.value = BalanceState(maxSendLightningSats = 100_000u)
        openRequest(incomingRequest(), lightningDestination(bolt11))
        whenever { payReviewedRequest() }.thenAnswer { refuse("cancelled") }

        confirmCurrentPayment()
        assertNull(sut.currentSheet.value)
        verify(toastManager).enqueue(check { assertEquals("PaymentRequestUnavailableToast", it.testTag) })

        clearInvocations(toastManager)
        openRequest(incomingRequest(), lightningDestination(bolt11))
        whenever { payReviewedRequest() }.thenAnswer { throw Refusal("may_be_paid", PaykitPayResult.MayBePaid) }
        sut.sendEffect.test {
            confirmCurrentPayment()
            assertIs<SendEffect.NavigateToPending>(expectMostRecentItem())
        }
        verify(toastManager, never()).enqueue(any())
    }

    @Test
    fun `a request whose destination changed shows the new one before it can be paid`() = test {
        val request = incomingRequest()
        stubLightningScan("lnbcrt1before", 2_000u)
        stubLightningScan("lnbcrt1after", 2_500u)
        balanceState.value = BalanceState(maxSendLightningSats = 100_000u)
        openRequest(request, lightningDestination("lnbcrt1before"))
        val changed = lightningDestination("lnbcrt1after", 2_500u)
        whenever { paykitRequests.destinations(any(), anyOrNull()) }.thenReturn(listOf(changed))
        whenever { payReviewedRequest() }
            .thenReturn(PaykitPayment(PaykitPayResult.Refused("destination_changed"), null))

        confirmCurrentPayment()

        assertIs<Sheet.Send>(sut.currentSheet.value)
        assertEquals(2_500uL, sut.sendUiState.value.amount)
        verify(toastManager, never()).enqueue(any())
        verifyBlocking(paykitRequests) { payReviewedRequest() }

        stubPaid(PaykitMethodAttempt.Rail.LIGHTNING, paymentHash = "010203")
        confirmCurrentPayment()
        verifyBlocking(paykitRequests) { pay(argThat { id == request.id }, any(), eq(changed), any()) }
    }

    @Test
    fun `a request whose record kept changing is reviewed again and never pays itself`() = test {
        val bolt11 = "lnbcrt1recordchanges"
        stubLightningScan(bolt11, 2_000u)
        balanceState.value = BalanceState(maxSendLightningSats = 100_000u)
        openRequest(incomingRequest(), lightningDestination(bolt11))
        whenever { payReviewedRequest() }.thenReturn(PaykitPayment(PaykitPayResult.Refused("conflict"), null))

        sut.sendEffect.test {
            confirmCurrentPayment()
            assertEquals(SendEffect.ReviewAgain, expectMostRecentItem())
        }

        assertIs<Sheet.Send>(sut.currentSheet.value)
        verify(toastManager, never()).enqueue(any())
        verifyBlocking(paykitRequests) { payReviewedRequest() }

        stubPaid(PaykitMethodAttempt.Rail.LIGHTNING, paymentHash = "010203")
        confirmCurrentPayment()
        verifyBlocking(paykitRequests, times(2)) { payReviewedRequest() }
    }

    @Test
    fun `a request that Paykit finds paid when it is opened or paid says so`() = test {
        whenever(context.getString(R.string.subscriptions__allowance_request_already_paid)).thenReturn("Paid")
        val bolt11 = "lnbcrt1paidelsewhere"
        stubLightningScan(bolt11, 2_000u)
        balanceState.value = BalanceState(maxSendLightningSats = 100_000u)
        openRequest(incomingRequest(), lightningDestination(bolt11))
        whenever { payReviewedRequest() }.thenReturn(PaykitPayment(PaykitPayResult.Refused("already_paid"), null))
        val attempts = listOf(
            suspend { confirmCurrentPayment() },
            suspend {
                stubDestinations { refuse("already_paid") }
                sut.openPaymentRequest(incomingRequest())
            },
        )
        for (attempt in attempts) {
            clearInvocations(toastManager)

            attempt()
            advanceUntilIdle()

            assertNull(sut.currentSheet.value)
            verify(toastManager).enqueue(
                check { assertEquals("AllowanceRequestPaidToast" to "Paid", it.testTag to it.title) }
            )
        }
        // The lists showed it as one to pay.
        verify(paykitRequests).notifyChanged()
    }

    @Test
    fun `a dollar request whose rate now gives another amount is reviewed again with that amount`() = test {
        val request = incomingRequest(Amount("usd", "2.50"))
        balanceState.value = BalanceState(maxSendOnchainSats = 100_000u)
        openRequest(request, onchainDestination(2_500u))
        assertEquals(2_500uL, sut.sendUiState.value.amount)
        val repriced = onchainDestination(2_600u)
        stubDestinations { listOf(repriced) }
        whenever { payReviewedRequest() }
            .thenReturn(PaykitPayment(PaykitPayResult.Refused("destination_changed"), null))

        sut.sendEffect.test {
            confirmCurrentPayment()
            assertEquals(SendEffect.ReviewAgain, expectMostRecentItem())
        }

        assertEquals(2_600uL, sut.sendUiState.value.amount)
        verify(toastManager, never()).enqueue(any())
        verifyBlocking(paykitRequests) { payReviewedRequest() }

        stubPaid(PaykitMethodAttempt.Rail.ONCHAIN, txid = "txid")
        confirmCurrentPayment()
        verifyBlocking(paykitRequests) { pay(argThat { id == request.id }, any(), eq(repriced), any()) }
    }

    @Test
    fun `a payment whose sheet closed goes on and reports by itself`() = test {
        val bolt11 = "lnbcrt1closedpayment"
        val finishPayment = CompletableDeferred<PaykitPayment>()
        stubLightningScan(bolt11, 2_000u)
        balanceState.value = BalanceState(maxSendLightningSats = 100_000u)
        openRequest(incomingRequest(), lightningDestination(bolt11))
        var screen: PaykitPaymentScreen? = null
        whenever { payReviewedRequest() }.doSuspendableAnswer {
            screen = it.getArgument(3)
            finishPayment.await()
        }
        confirmCurrentPayment()
        assertEquals(true, screen?.isShown())

        sut.sendEffect.test {
            sut.hideSheet()
            advanceUntilIdle()
            assertEquals(false, screen?.isShown())
            finishPayment.complete(PaykitPayment(PAID, null))
            advanceUntilIdle()
            expectNoEvents()
        }
    }

    @Test
    fun `the first savings sync lets a payment request on savings be swiped for its own amount`() = test {
        val nodeState = MutableStateFlow(LightningState(nodeLifecycleState = NodeLifecycleState.Running))
        whenever(lightningRepo.lightningState).thenReturn(nodeState)
        sut = createViewModel()
        balanceState.value = BalanceState(maxSendOnchainSats = 100_000u)
        openRequest(incomingRequest(), onchainDestination(2_000u))
        assertEquals(SendMethod.ONCHAIN, sut.sendUiState.value.payMethod)
        // Switched to Savings before the sync found its coins
        balanceState.value = BalanceState(maxSendOnchainSats = 0u)
        setSendState(sut.sendUiState.value.copy(isAmountInputValid = false))
        whenever(lightningRepo.estimateMaxSendOnchain(any(), any(), anyOrNull())).thenReturn(Result.success(99_000uL))

        nodeState.value = LightningState(nodeLifecycleState = NodeLifecycleState.Running, lastSuccessfulSyncAt = 1L)
        advanceUntilIdle()

        assertEquals(2_000uL, sut.sendUiState.value.amount)
        assertFalse(sut.sendUiState.value.isMaxAmount)
        assertTrue(sut.onSendSwipeRelease(sut.sendUiState.value))
    }

    @Test
    fun `incoming onchain request funded by hardware composes the payment once`() = test {
        val onchainInfo = mock<IBtInfoOnchain>()
        val btInfo = mock<IBtInfo>()
        whenever(onchainInfo.feeRates).thenReturn(FeeRates(fast = 5u, mid = 3u, slow = 1u))
        whenever(btInfo.onchain).thenReturn(onchainInfo)
        whenever(blocktankRepo.blocktankState).thenReturn(MutableStateFlow(BlocktankState(info = btInfo)))
        stubSyncedSavings()
        balanceState.value = BalanceState(maxSendOnchainSats = 1_000u)
        hwWallets.value = persistentListOf(hardwareWallet(fundingBalanceSats = 50_000uL))
        whenever { hwWalletRepo.estimateFundingMiningFee(any(), any(), any(), any()) }
            .thenReturn(Result.success(250uL))
        whenever { hwWalletRepo.maxSpendableFunding(any(), any(), any()) }.thenReturn(Result.success(48_000uL))

        openRequest(incomingRequest(PaykitBitcoin.amount(20_000u)), onchainDestination(20_000u))

        val state = sut.sendUiState.value
        assertEquals(SendRoute.Confirm, assertIs<Sheet.Send>(sut.currentSheet.value).route)
        assertEquals(HARDWARE_WALLET_ID, state.hardwareWalletId)
        assertEquals(SendMethod.ONCHAIN, state.payMethod)
        assertEquals(49_750uL, state.hardwareAvailableSats)
        assertFalse(state.onchainFeeUi.isLoading)
        assertTrue(state.onchainFeeUi.estimates.isEmpty())
        verify(hwWalletRepo, never()).maxSpendableFunding(any(), any(), any())
        verify(hwWalletRepo, times(2)).estimateFundingMiningFee(
            eq(HARDWARE_WALLET_ID),
            eq(REGTEST_ADDRESS),
            eq(20_000uL),
            any(),
        )
    }

    @Test
    fun `incoming onchain requests below minimum explain the minimum instead of a shortfall`() = test {
        balanceState.value = BalanceState(maxSendOnchainSats = 100_000u)
        whenever(context.getString(R.string.wallet__lnurl_pay__error_min__title)).thenReturn("Amount Too Low")
        whenever(context.getString(R.string.wallet__lnurl_pay__error_min__description))
            .thenReturn("The minimum amount for this invoice is ₿ {amount}.")
        whenever(formatMoneyValue(547uL)).thenReturn("547")

        for (sats in listOf(1uL, 546uL)) {
            openRequest(incomingRequest(PaykitBitcoin.amount(sats)), onchainDestination(sats))
            assertNull(sut.currentSheet.value)
        }

        verify(toastManager, times(2)).enqueue(
            check {
                assertEquals("PaymentRequestAmountTooLowToast", it.testTag)
                assertEquals("Amount Too Low", it.title)
                assertEquals("The minimum amount for this invoice is ₿ 547.", it.description)
            },
        )
        verify(context, never()).getString(R.string.other__pay_insufficient_savings_amount_description)
    }

    @Test
    fun `an onchain request no balance covers says how much is missing and leaves the swipe off`() = test {
        stubSyncedSavings()
        balanceState.value = BalanceState(maxSendOnchainSats = 5_000u)
        whenever(context.getString(R.string.other__pay_insufficient_savings_amount_description))
            .thenReturn("₿ {amount} more needed to pay this Bitcoin invoice.")
        whenever(formatMoneyValue(15_000uL)).thenReturn("15 000")

        openRequest(incomingRequest(PaykitBitcoin.amount(20_000u)), onchainDestination(20_000u))

        assertEquals(SendRoute.Confirm, assertIs<Sheet.Send>(sut.currentSheet.value).route)
        assertFalse(sut.sendUiState.value.canSwipeToPay())
        verify(toastManager).enqueue(
            check { assertEquals("₿ 15 000 more needed to pay this Bitcoin invoice.", it.description) },
        )
    }

    @Test
    fun `an onchain request opens without a shortfall until savings are synced`() = test {
        balanceState.value = BalanceState(maxSendOnchainSats = 5_000u)

        openRequest(incomingRequest(PaykitBitcoin.amount(20_000u)), onchainDestination(20_000u))

        assertEquals(SendRoute.Confirm, assertIs<Sheet.Send>(sut.currentSheet.value).route)
        assertFalse(sut.sendUiState.value.canSwipeToPay())
        verify(toastManager, never()).enqueue(any())
    }

    @Test
    fun `a request is the user's to pay while its sheet is prepared and open, however that ends`() = test {
        val request = incomingRequest(PaykitBitcoin.amount(20_000u))
        val endings = listOf<Pair<String, () -> Unit>>(
            "closed" to { sut.hideSheet() },
            "replaced" to { sut.showSheet(Sheet.Receive()) },
        )
        stubDestinations { emptyList() }
        sut.setIsAuthenticated(true)
        for ((case, end) in endings) {
            val prepared = CompletableDeferred<List<PaykitDestination>>()
            whenever { paykitRequests.destinations(any(), anyOrNull()) }.doSuspendableAnswer { prepared.await() }
            clearInvocations(automaticPayments)
            sut.openPaymentRequest(request)
            advanceUntilIdle()
            verify(automaticPayments, Mockito.description(case)).setOpenRequest(request.key)

            prepared.complete(listOf(onchainDestination(20_000u)))
            advanceUntilIdle()
            verify(automaticPayments, never().description(case)).setOpenRequest(null)

            end()
            advanceUntilIdle()
            verify(automaticPayments, Mockito.description(case)).setOpenRequest(null)
        }
    }

    @Test
    fun `hardware funded request keeps its amount when the speed changes`() = test {
        openRequestOnHardware(incomingRequest(PaykitBitcoin.amount(20_000u)), 20_000u)

        sut.setTransactionSpeed(TransactionSpeed.Fast)
        advanceUntilIdle()

        assertEquals(HARDWARE_WALLET_ID, sut.sendUiState.value.hardwareWalletId)
        assertEquals(20_000uL, sut.sendUiState.value.amount)
        assertFalse(sut.sendUiState.value.isMaxAmount)
    }

    @Test
    fun `a request signed by a hardware wallet pays that transaction once`() = test {
        val request = incomingRequest(PaykitBitcoin.amount(20_000u))
        openRequestOnHardware(request, 20_000u)
        val signed = HwFundingSignedTx(signedTx, miningFeeSats = 250u, feeRate = 3u, totalSpent = 20_250u)
        val txId = SignedTransactionId.fromHex(signedTx)
        whenever { payReviewedRequest() }.thenReturn(PaykitPayment(PAID, null))

        assertEquals(HwRequestPayment.Sent(txId, isPending = false), sut.payRequestWithHardware(signed))

        val plan = PaykitPaymentPlan(
            rail = PaykitMethodAttempt.Rail.ONCHAIN,
            amountSats = 20_000u,
            signedTransaction = PaykitSignedTransaction(txId, signedTx, 250u),
        )
        verifyBlocking(paykitRequests) { pay(argThat { id == request.id }, eq(plan), any(), any()) }
    }

    @Test
    fun `a request's hardware transaction an ordinary send holds, or may hold, may be out already`() = test {
        val request = incomingRequest(PaykitBitcoin.amount(20_000u))
        openRequestOnHardware(request, 20_000u)
        val signed = HwFundingSignedTx(signedTx, miningFeeSats = 250u, feeRate = 3u, totalSpent = 20_250u)
        val held = HwRetainedSend(HARDWARE_WALLET_ID, "address", 20_000u, signedTx.uppercase(), 250u, 3u, 20_250u)
        val records = listOf(
            Result.success(held) to true,
            Result.failure<HwRetainedSend?>(AppError("unreadable")) to true,
            Result.success(held.copy(serializedTx = "00")) to false,
        )
        whenever { payReviewedRequest() }.thenReturn(PaykitPayment(PaykitPayResult.Pending, null))
        for ((record, mayBeOut) in records) {
            whenever { hwRetainedSendRepo.record(HARDWARE_WALLET_ID) }.thenReturn(record)
            clearInvocations(paykitRequests)

            sut.payRequestWithHardware(signed)

            val plan = argumentCaptor<PaykitPaymentPlan>()
            verifyBlocking(paykitRequests) { pay(argThat { id == request.id }, plan.capture(), any(), any()) }
            assertEquals(mayBeOut, plan.firstValue.signedTransaction?.mayBeOut, "$record")
        }

        // Without the wallet nothing tells.
        setSendState(sut.sendUiState.value.copy(hardwareWalletId = null))
        clearInvocations(paykitRequests)

        sut.payRequestWithHardware(signed)

        val plan = argumentCaptor<PaykitPaymentPlan>()
        verifyBlocking(paykitRequests) { pay(argThat { id == request.id }, plan.capture(), any(), any()) }
        assertEquals(true, plan.firstValue.signedTransaction?.mayBeOut)
    }

    @Test
    fun `a hardware payment nothing confirms yet is pending and a refused one isn't sent`() = test {
        openRequestOnHardware(incomingRequest(PaykitBitcoin.amount(20_000u)), 20_000u)
        val signed = HwFundingSignedTx(signedTx, miningFeeSats = 250u, feeRate = 3u, totalSpent = 20_250u)
        val txId = SignedTransactionId.fromHex(signedTx)
        whenever { payReviewedRequest() }.thenReturn(PaykitPayment(PaykitPayResult.Pending, null))
        assertEquals(HwRequestPayment.Sent(txId, isPending = true), sut.payRequestWithHardware(signed))

        whenever { payReviewedRequest() }
            .thenReturn(PaykitPayment(PaykitPayResult.Refused("destination_changed"), null))
        sut.sendEffect.test {
            assertEquals(HwRequestPayment.Changed, sut.payRequestWithHardware(signed))
            advanceUntilIdle()
            // The review is approved again before the new transaction is signed.
            assertEquals(SendEffect.ReviewAgain, expectMostRecentItem())
        }

        whenever { payReviewedRequest() }.thenReturn(PaykitPayment(PaykitPayResult.Refused("deadline_passed"), null))
        clearInvocations(toastManager)
        assertEquals(HwRequestPayment.NotSent, sut.payRequestWithHardware(signed))
        assertNull(sut.currentSheet.value)
        // The presenter reports the same expiry, which the review told.
        expiredRequests.emit(listOf(incomingRequest(PaykitBitcoin.amount(20_000u))))
        advanceUntilIdle()
        verify(toastManager).enqueue(check { assertEquals("PaymentRequestExpiredToast", it.testTag) })
    }

    @Test
    fun `a hardware payment whose destination changed goes back to the review of the new one`() = test {
        openRequestOnHardware(incomingRequest(PaykitBitcoin.amount(20_000u)), 20_000u)
        val signed = HwFundingSignedTx(signedTx, miningFeeSats = 250u, feeRate = 3u, totalSpent = 20_250u)
        stubDestinations { listOf(onchainDestination(35_000u).copy(payload = OTHER_REGTEST_ADDRESS)) }
        whenever { payReviewedRequest() }
            .thenReturn(PaykitPayment(PaykitPayResult.Refused("destination_changed"), null))

        sut.sendEffect.test {
            assertEquals(HwRequestPayment.Changed, sut.payRequestWithHardware(signed))
            advanceUntilIdle()
            assertEquals(SendEffect.ReviewAgain, expectMostRecentItem())
        }

        val state = sut.sendUiState.value
        assertEquals(HARDWARE_WALLET_ID, state.hardwareWalletId)
        assertEquals(OTHER_REGTEST_ADDRESS to 35_000uL, state.address to state.amount)
        assertTrue(state.confirmedWarnings.isEmpty())
    }

    @Test
    fun `a request paid from a hardware wallet gets its contact in that wallet's activity`() = test {
        openRequestOnHardware(incomingRequest(PaykitBitcoin.amount(20_000u)), 20_000u)

        sut.onSendSuccess(
            NewTransactionSheetDetails(
                type = NewTransactionSheetType.ONCHAIN,
                direction = NewTransactionSheetDirection.SENT,
                paymentHashOrTxId = "txid",
                sats = 20_000L,
                activityWalletId = HARDWARE_WALLET_ID,
            ),
        )
        advanceUntilIdle()

        verifyBlocking(activityRepo) {
            setContact(testPublicKey, "txid", syncLdkPayments = false, walletId = HARDWARE_WALLET_ID)
        }
    }

    @Test
    fun `a USDT request sends only the reviewed quote within its fee`() = test {
        val request = incomingRequest(PaykitUsdtProfile.amount(5_000_000u))
        val usdt = usdtDestination(5_000_000u)
        usdtState.value = UsdtWalletState(balance = 50_000_000u)
        openRequest(request, usdt)
        val quote = usdtQuote(amount = 5_000_000u, maximumFee = 20u)
        // One whose end isn't known is on its way too, never "not sent".
        whenever { payReviewedRequest() }.thenReturn(PaykitPayment(PaykitPayResult.Pending, null))

        sut.sendPaykitUsdt(quote)

        val plan = PaykitPaymentPlan(
            rail = PaykitMethodAttempt.Rail.USDT,
            usdtUnits = 5_000_000u,
            usdtFeeCap = 20u,
            usdtQuoteId = "quote",
        )
        verifyBlocking(paykitRequests) { pay(argThat { id == request.id }, eq(plan), eq(usdt), any()) }
        val otherAmount = runCatching { sut.sendPaykitUsdt(quote.copy(amount = 4_000_000u)) }
        assertIs<PaykitPaymentRefusedError>(otherAmount.exceptionOrNull())
        verifyBlocking(paykitRequests) { payReviewedRequest() }
    }

    @Test
    fun `a USDT request something may have paid already is pending, never submitted`() = test {
        usdtState.value = UsdtWalletState(balance = 50_000_000u)
        openRequest(incomingRequest(PaykitUsdtProfile.amount(5_000_000u)), usdtDestination(5_000_000u))
        whenever { payReviewedRequest() }.thenReturn(PaykitPayment(PaykitPayResult.MayBePaid, null))

        sut.sendEffect.test {
            val left = assertFailsWith<PaykitPaymentChangedError> {
                sut.sendPaykitUsdt(usdtQuote(amount = 5_000_000u, maximumFee = 20u))
            }
            assertTrue(left.leavesReview)
            advanceUntilIdle()
            assertEquals(
                SendEffect.NavigateToPending("", amount = 0L, observeResolution = false, isOnchain = false),
                expectMostRecentItem(),
            )
        }
        verify(toastManager, never()).enqueue(any())
    }

    @Test
    fun `a USDT request something may have paid already is pending also when Paykit throws that`() = test {
        usdtState.value = UsdtWalletState(balance = 50_000_000u)
        openRequest(incomingRequest(PaykitUsdtProfile.amount(5_000_000u)), usdtDestination(5_000_000u))
        whenever { payReviewedRequest() }.thenAnswer { throw Refusal("attempt_failed", PaykitPayResult.MayBePaid) }

        sut.sendEffect.test {
            assertFailsWith<PaykitPaymentChangedError> {
                sut.sendPaykitUsdt(usdtQuote(amount = 5_000_000u, maximumFee = 20u))
            }
            advanceUntilIdle()
            assertIs<SendEffect.NavigateToPending>(expectMostRecentItem())
        }
        verify(toastManager, never()).enqueue(any())
    }

    @Test
    fun `a USDT request paid before closes its review and says so`() = test {
        usdtState.value = UsdtWalletState(balance = 50_000_000u)
        for ((code, testTag) in paidBefore) {
            openRequest(incomingRequest(PaykitUsdtProfile.amount(5_000_000u)), usdtDestination(5_000_000u))
            assertIs<Sheet.Send>(sut.currentSheet.value)
            clearInvocations(toastManager)
            whenever { payReviewedRequest() }.thenReturn(PaykitPayment(PaykitPayResult.Refused(code), null))

            assertFailsWith<PaykitPaymentChangedError>(code) {
                sut.sendPaykitUsdt(usdtQuote(amount = 5_000_000u, maximumFee = 20u))
            }
            advanceUntilIdle()

            assertNull(sut.currentSheet.value, code)
            verify(toastManager).enqueue(check { assertEquals(testTag, it.testTag) })
        }
    }

    @Test
    fun `a USDT request that is over closes its review and says so, and the next opening can pay`() = test {
        val quote = usdtQuote(amount = 5_000_000u, maximumFee = 20u)
        usdtState.value = UsdtWalletState(balance = 50_000_000u)
        for ((code, testTag) in requestEnded) {
            openRequest(incomingRequest(PaykitUsdtProfile.amount(5_000_000u)), usdtDestination(5_000_000u))
            assertIs<Sheet.Send>(sut.currentSheet.value)
            clearInvocations(toastManager)
            whenever { payReviewedRequest() }.thenReturn(PaykitPayment(PaykitPayResult.Refused(code), null))

            assertFailsWith<PaykitPaymentChangedError>(code) { sut.sendPaykitUsdt(quote) }
            advanceUntilIdle()

            assertNull(sut.currentSheet.value, code)
            verify(toastManager).enqueue(check { assertEquals(testTag, it.testTag, code) })
            // The opening that was refused is over, though nothing was sent.
            assertFailsWith<PaykitPaymentRefusedError>(code) { sut.sendPaykitUsdt(quote) }
        }

        openRequest(incomingRequest(PaykitUsdtProfile.amount(5_000_000u)), usdtDestination(5_000_000u))
        whenever { payReviewedRequest() }.thenReturn(PaykitPayment(PaykitPayResult.Pending, null))
        sut.sendPaykitUsdt(quote)

        verifyBlocking(paykitRequests, times(requestEnded.size + 1)) { payReviewedRequest() }
    }

    @Test
    fun `a USDT request canceled meanwhile closes its review also when Paykit throws that`() = test {
        usdtState.value = UsdtWalletState(balance = 50_000_000u)
        openRequest(incomingRequest(PaykitUsdtProfile.amount(5_000_000u)), usdtDestination(5_000_000u))
        whenever { payReviewedRequest() }.thenAnswer { refuse("cancelled") }

        assertFailsWith<PaykitPaymentChangedError> {
            sut.sendPaykitUsdt(usdtQuote(amount = 5_000_000u, maximumFee = 20u))
        }
        advanceUntilIdle()

        assertNull(sut.currentSheet.value)
        verify(toastManager).enqueue(check { assertEquals("PaymentRequestUnavailableToast", it.testTag) })
    }

    @Test
    fun `a changed USDT request that leaves its review asks for no new quote there`() = test {
        val changes = listOf<() -> List<PaykitDestination>>(
            // More than there is goes back to the amount, and one that can't be paid any more closes.
            { listOf(usdtDestination(60_000_000u)) },
            { refuse("cancelled") },
        )
        usdtState.value = UsdtWalletState(balance = 50_000_000u)
        whenever { payReviewedRequest() }
            .thenReturn(PaykitPayment(PaykitPayResult.Refused("destination_changed"), null))
        changes.forEachIndexed { index, change ->
            openRequest(incomingRequest(PaykitUsdtProfile.amount(5_000_000u)), usdtDestination(5_000_000u))
            stubDestinations(change)

            val changedError = assertFailsWith<PaykitPaymentChangedError>("$index") {
                sut.sendPaykitUsdt(usdtQuote(amount = 5_000_000u, maximumFee = 20u))
            }

            assertTrue(changedError.leavesReview, "$index")
            sut.hideSheet()
            advanceUntilIdle()
        }
    }

    @Test
    fun `a USDT payment refused as another phone goes on has the open wallet asked`() = test {
        usdtState.value = UsdtWalletState(balance = 50_000_000u)
        openRequest(incomingRequest(PaykitUsdtProfile.amount(5_000_000u)), usdtDestination(5_000_000u))
        whenever { payReviewedRequest() }.thenAnswer { refuse("paused") }

        assertFailsWith<PaykitPaymentRefusedError> {
            sut.sendPaykitUsdt(usdtQuote(amount = 5_000_000u, maximumFee = 20u))
        }

        verify(paykitWalletService).onPauseTold()
    }

    @Test
    fun `a USDT payment that fails without a reason from Paykit keeps its review and its error`() = test {
        usdtState.value = UsdtWalletState(balance = 50_000_000u)
        openRequest(incomingRequest(PaykitUsdtProfile.amount(5_000_000u)), usdtDestination(5_000_000u))
        whenever { payReviewedRequest() }.thenAnswer { throw AppError("offline") }

        val failure = assertFailsWith<AppError> {
            sut.sendPaykitUsdt(usdtQuote(amount = 5_000_000u, maximumFee = 20u))
        }
        advanceUntilIdle()

        assertEquals("offline", failure.message)
        assertIs<Sheet.Send>(sut.currentSheet.value)
        verify(toastManager, never()).enqueue(any())
    }

    @Test
    fun `a USDT transfer that was begun stays in its review when Paykit throws a refusal`() = test {
        usdtState.value = UsdtWalletState(balance = 50_000_000u)
        val request = incomingRequest(PaykitUsdtProfile.amount(5_000_000u))
        openRequest(request, usdtDestination(5_000_000u))
        whenever { payReviewedRequest() }.thenAnswer {
            showUsdtTransfer(UsdtTransferStatus.PENDING)
            refuse("cancelled")
        }

        assertFailsWith<Refusal> { sut.sendPaykitUsdt(usdtQuote(amount = 5_000_000u, maximumFee = 20u)) }
        val ended = request.copy(status = PaykitIncomingRequest.Status.CANCELLED)
        whenever { paykitRequests.incomingRequests() }.thenReturn(listOf(ended))
        requestChanges.emit(Unit)
        advanceUntilIdle()

        assertIs<Sheet.Send>(sut.currentSheet.value)
        verify(toastManager, never()).enqueue(any())
    }

    @Test
    fun `a USDT request that can still be paid keeps its review once refused`() = test {
        usdtState.value = UsdtWalletState(balance = 50_000_000u)
        openRequest(incomingRequest(PaykitUsdtProfile.amount(5_000_000u)), usdtDestination(5_000_000u))
        for (code in listOf("no_destination", "transfer", "waiting_for_list", "message_too_large")) {
            whenever { payReviewedRequest() }.thenReturn(PaykitPayment(PaykitPayResult.Refused(code), null))

            assertFailsWith<PaykitPaymentRefusedError>(code) {
                sut.sendPaykitUsdt(usdtQuote(amount = 5_000_000u, maximumFee = 20u))
            }
            advanceUntilIdle()

            assertIs<Sheet.Send>(sut.currentSheet.value, code)
        }
        verify(toastManager, never()).enqueue(any())
    }

    @Test
    fun `an earlier savings payment still open is shown before any coin of a request is picked`() = test {
        balanceState.value = BalanceState(maxSendOnchainSats = 100_000u)
        openRequest(incomingRequest(), onchainDestination(2_000u))
        val earlier = OnchainSendAttempt(
            walletId = WalletScope.default,
            attemptId = "earlier",
            requestId = null,
            orderId = null,
            address = REGTEST_ADDRESS,
            amountSats = 7_000u,
            isMaxAmount = false,
            feeRateSatsPerVByte = 1u,
            isTransfer = false,
            channelId = null,
            tags = emptyList(),
            evidence = OnchainSendEvidence.Unknown,
            txid = "ab".repeat(32),
            candidateTxids = listOf("ab".repeat(32)),
        )
        whenever { lightningRepo.currentOnchainSendAttempt() }.thenReturn(earlier)

        sut.sendEffect.test {
            sut.setSendEvent(SendEvent.PayConfirmed)
            advanceUntilIdle()
            val effect = assertIs<SendEffect.NavigateToPending>(expectMostRecentItem())
            assertEquals("ab".repeat(32), effect.paymentHash)
            assertTrue(effect.isOnchain)
        }

        verifyBlocking(paykitRequests, never()) { payReviewedRequest() }
        // Once it is settled, the request can be paid.
        whenever { lightningRepo.currentOnchainSendAttempt() }.thenReturn(null)
        sut.hideSheet()
        openRequest(incomingRequest(), onchainDestination(2_000u))
        stubPaid(PaykitMethodAttempt.Rail.ONCHAIN, txid = "txid")
        confirmCurrentPayment()
        verifyBlocking(paykitRequests) { payReviewedRequest() }
    }

    @Test
    fun `only the first payment itself may end as subscribed once an earlier savings payment is shown`() = test {
        val period = firstPeriod()
        val earlier = OnchainSendAttempt(
            walletId = WalletScope.default,
            attemptId = "earlier",
            requestId = null,
            orderId = null,
            address = REGTEST_ADDRESS,
            amountSats = 7_000u,
            isMaxAmount = false,
            feeRateSatsPerVByte = 1u,
            isTransfer = false,
            channelId = null,
            tags = emptyList(),
            evidence = OnchainSendEvidence.Unknown,
            txid = "ab".repeat(32),
            candidateTxids = listOf("ab".repeat(32)),
        )
        for ((paysFor, isSubscribedShown) in listOf(null to false, period.key to true)) {
            whenever { lightningRepo.currentOnchainSendAttempt() }.thenReturn(null)
            whenever { paykitSavingsRetry.paysFor(earlier) }.thenReturn(paysFor)
            openFirstPayment(period, onchainDestination(2_000u), spendable = 0u, savings = 100_000u)
            assertTrue(sut.sendUiState.value.isInitialSubscriptionPayment)
            whenever { lightningRepo.currentOnchainSendAttempt() }.thenReturn(earlier)

            sut.sendEffect.test {
                sut.setSendEvent(SendEvent.PayConfirmed)
                advanceUntilIdle()
                // The earlier payment is what Send shows now.
                val effect = assertIs<SendEffect.NavigateToPending>(expectMostRecentItem())
                assertEquals("ab".repeat(32), effect.paymentHash)
            }

            assertEquals(isSubscribedShown, sut.sendUiState.value.isInitialSubscriptionPayment, "$paysFor")
            sut.hideSheet()
            advanceUntilIdle()
        }
    }

    @Test
    fun `coins the user picked for a request are the only ones it is paid with`() = test {
        val picked = SpendableUtxo(OutPoint("bb".repeat(32), 3u), 40_000u)
        settingsData.value = settingsData.value.copy(coinSelectAuto = false)
        balanceState.value = BalanceState(maxSendOnchainSats = 100_000u)
        openRequest(incomingRequest(), onchainDestination(2_000u))
        stubPaid(PaykitMethodAttempt.Rail.ONCHAIN, txid = "txid")

        sut.sendEffect.test {
            swipeToPay()
            advanceUntilIdle()
            assertEquals(SendEffect.NavigateToCoinSelection, expectMostRecentItem())
            sut.setSendEvent(SendEvent.CoinSelectionContinue(listOf(picked)))
            advanceUntilIdle()
            cancelAndIgnoreRemainingEvents()
        }
        confirmCurrentPayment()

        assertEquals(listOf(picked.outpoint), paidPlan().coins)
        verify(lightningRepo, never()).determineUtxosToSpend(any(), any())
    }

    @Test
    fun `a request on savings is paid at the fee and coins shown while they can be spent`() = test {
        val coin = SpendableUtxo(OutPoint("aa".repeat(32), 1u), 50_000u)
        val other = SpendableUtxo(OutPoint("cc".repeat(32), 0u), 60_000u)
        settingsData.value = settingsData.value.copy(coinSelectAuto = true)
        whenever(lightningRepo.determineUtxosToSpend(any(), any())).thenReturn(listOf(coin))
        whenever(lightningRepo.listSpendableOutputs()).thenReturn(Result.success(listOf(coin, other)))
        balanceState.value = BalanceState(maxSendOnchainSats = 100_000u)
        openRequest(incomingRequest(), onchainDestination(2_000u))
        val shown = sut.sendUiState.value.onchainFeeUi.sats
        // The wallet would pick others now, which cost another fee.
        whenever(lightningRepo.determineUtxosToSpend(any(), any())).thenReturn(listOf(other))
        stubPaid(PaykitMethodAttempt.Rail.ONCHAIN, txid = "txid")

        confirmCurrentPayment()

        val plan = paidPlan()
        assertEquals(listOf(coin.outpoint), plan.coins)
        assertEquals(shown?.toULong(), plan.savingsFeeCapSats)
    }

    @Test
    fun `a request whose fee rose with other coins is reviewed at theirs unless the user picked the old ones`() = test {
        val coin = SpendableUtxo(OutPoint("aa".repeat(32), 1u), 50_000u)
        val other = SpendableUtxo(OutPoint("cc".repeat(32), 0u), 60_000u)
        val failed = PaykitPayResult.Outcome(PaymentOutcome.Failed("attempt", "message"))
        val attempt = paykitAttempt(PaykitMethodAttempt.Rail.ONCHAIN).copy(failure = PaykitPaymentFailure.FEE_CHANGED)
        whenever(lightningRepo.listSpendableOutputs()).thenReturn(Result.success(listOf(coin, other)))
        whenever { lightningRepo.calculateTotalFee(any(), anyOrNull(), any(), anyOrNull(), anyOrNull(), any()) }
            .doSuspendableAnswer {
                val coins = it.getArgument<List<SpendableUtxo>?>(3)
                Result.success(if (coins == listOf(other)) 300uL else 100uL)
            }
        balanceState.value = BalanceState(maxSendOnchainSats = 100_000u)
        for ((isAuto, reviewed, feeSats) in listOf(Triple(true, other, 300L), Triple(false, coin, 100L))) {
            settingsData.value = settingsData.value.copy(coinSelectAuto = isAuto)
            whenever(lightningRepo.determineUtxosToSpend(any(), any())).thenReturn(listOf(coin))
            openRequest(incomingRequest(), onchainDestination(2_000u))
            setSendState(sut.sendUiState.value.copy(selectedUtxos = persistentListOf(coin)))
            // Another phone spent the coin before the swipe.
            whenever(lightningRepo.determineUtxosToSpend(any(), any())).thenReturn(listOf(other))
            whenever { payReviewedRequest() }.thenReturn(PaykitPayment(failed, attempt))

            confirmCurrentPayment()

            verifyBlocking(paykitRequests) { payReviewedRequest() }
            assertEquals<List<SpendableUtxo>?>(listOf(reviewed), sut.sendUiState.value.selectedUtxos)
            assertEquals(feeSats, sut.sendUiState.value.onchainFeeUi.sats)
            assertTrue(sut.sendUiState.value.canSwipeToPay())
            sut.hideSheet()
            clearInvocations(paykitRequests)
        }
    }

    @Test
    fun `a request gets every payment warning of an ordinary send`() = test {
        settingsData.value = settingsData.value.copy(enableSendAmountWarning = true)
        balanceState.value = BalanceState(maxSendOnchainSats = 3_000u)
        val dollars = mapOf(2_000L to "150", 1_500L to "20", 100L to "1")
        for ((sats, usd) in dollars) {
            whenever(currencyRepo.convertSatsToFiat(eq(sats), eq("USD"))).thenReturn(Result.success(usd(usd)))
        }
        openRequest(incomingRequest(), onchainDestination(2_000u))
        setSendState(sut.sendUiState.value.run { copy(onchainFeeUi = onchainFeeUi.copy(sats = 1_500L)) })
        stubPaid(PaykitMethodAttempt.Rail.ONCHAIN, txid = "txid")

        val warnings = listOf(
            SanityWarning.OVER_HALF_BALANCE,
            SanityWarning.VALUE_OVER_100_USD,
            SanityWarning.FEE_OVER_HALF_VALUE,
            SanityWarning.FEE_OVER_10_USD,
        )
        swipeToPay()
        advanceUntilIdle()
        for (warning in warnings) {
            assertEquals(warning, sut.sendUiState.value.showSanityWarningDialog)
            verifyBlocking(paykitRequests, never()) { payReviewedRequest() }
            sut.setSendEvent(SendEvent.ConfirmAmountWarning(warning))
            advanceUntilIdle()
        }
        assertNull(sut.sendUiState.value.showSanityWarningDialog)
    }

    @Test
    fun `a request on lightning warns over half of spending and over 100 dollars`() = test {
        val bolt11 = "lnbcrt1warnedrequest"
        settingsData.value = settingsData.value.copy(enableSendAmountWarning = true)
        stubLightningScan(bolt11, 2_000u)
        balanceState.value = BalanceState(maxSendLightningSats = 3_000u)
        whenever(currencyRepo.convertSatsToFiat(any(), eq("USD"))).thenReturn(Result.success(usd("150")))
        openRequest(incomingRequest(), lightningDestination(bolt11))

        swipeToPay()
        advanceUntilIdle()
        assertEquals(SanityWarning.OVER_HALF_BALANCE, sut.sendUiState.value.showSanityWarningDialog)

        sut.setSendEvent(SendEvent.ConfirmAmountWarning(SanityWarning.OVER_HALF_BALANCE))
        advanceUntilIdle()
        assertEquals(SanityWarning.VALUE_OVER_100_USD, sut.sendUiState.value.showSanityWarningDialog)
        verifyBlocking(paykitRequests, never()) { payReviewedRequest() }
    }

    @Test
    fun `a hardware payment for a request something may have paid already is pending, not signed again`() = test {
        openRequestOnHardware(incomingRequest(PaykitBitcoin.amount(20_000u)), 20_000u)
        val signed = HwFundingSignedTx(signedTx, miningFeeSats = 250u, feeRate = 3u, totalSpent = 20_250u)
        whenever { payReviewedRequest() }.thenReturn(PaykitPayment(PaykitPayResult.MayBePaid, null))

        sut.sendEffect.test {
            assertEquals(HwRequestPayment.Changed, sut.payRequestWithHardware(signed))
            advanceUntilIdle()
            val effect = assertIs<SendEffect.NavigateToPending>(expectMostRecentItem())
            assertEquals("", effect.paymentHash)
        }
        verify(toastManager, never()).enqueue(any())
    }

    @Test
    fun `a hardware payment for a request paid before closes Send and says so`() = test {
        val signed = HwFundingSignedTx(signedTx, miningFeeSats = 250u, feeRate = 3u, totalSpent = 20_250u)
        for ((code, testTag) in paidBefore) {
            openRequestOnHardware(incomingRequest(PaykitBitcoin.amount(20_000u)), 20_000u)
            assertIs<Sheet.Send>(sut.currentSheet.value)
            whenever { payReviewedRequest() }.thenReturn(PaykitPayment(PaykitPayResult.Refused(code), null))

            assertEquals(HwRequestPayment.NotSent, sut.payRequestWithHardware(signed), code)
            advanceUntilIdle()

            assertNull(sut.currentSheet.value, code)
            verify(toastManager).enqueue(check { assertEquals(testTag, it.testTag) })
        }
    }

    // endregion

    @Test
    fun `lightning send rejects an invoice amount different from the reviewed amount`() = test {
        setSendState(
            SendUiState(
                amount = 1_000u,
                payMethod = SendMethod.LIGHTNING,
                decodedInvoice = lightningInvoice("lnbcrt1contactfixed", amountSats = 10_000u),
            ),
        )

        sut.setSendEvent(SendEvent.PayConfirmed)
        advanceUntilIdle()

        verify(lightningRepo, never()).payInvoice(any(), anyOrNull(), anyOrNull(), any())
        verify(toastManager).enqueue(check { assertEquals("PaymentFailedToast", it.testTag) })
    }

    // region paying a contact without a request

    @Test
    fun `a contact's address is weighed against spark's balance, not the lightning limit`() = test {
        balanceState.value = BalanceState(maxSendLightningSats = 997_506u)
        whenever(lightningRepo.canWithdrawWithSpark(999_000u)).thenReturn(true)
        whenever { paykitRails.spendingOnchainQuote(eq(REGTEST_ADDRESS), eq(999_000u), any(), any()) }
            .thenReturn(PaykitSpendingQuote.Fee(500u, swapProvider = null))
        openContact(private = { listOf(onchainDestination(1u)) })
        sut.setSendEvent(SendEvent.PaymentMethodSelect(SendFundingSource.Spending))
        advanceUntilIdle()

        enterContactAmount(999_000u)

        assertTrue(sut.sendUiState.value.isAmountInputValid)
        assertEquals(PaykitRouteUi.SpendingOnchain(feeSats = 500u), sut.sendUiState.value.spendingOnchain)
    }

    @Test
    fun `paying a contact opens the amount and pays exactly what was entered and reviewed`() = test {
        val bolt11 = "lnbcrt1contact"
        val lightning = lightningDestination(bolt11, 1u)
        stubLightningScan(bolt11, 0u)
        balanceState.value = BalanceState(maxSendLightningSats = 100_000u)
        openContact(private = { listOf(lightning) })
        assertEquals(SendRoute.Amount, assertIs<Sheet.Send>(sut.currentSheet.value).route)
        assertEquals(0uL, sut.sendUiState.value.amount)
        assertTrue(sut.sendUiState.value.isAmountEditable)
        stubContactPaid(PaykitMethodAttempt.Rail.LIGHTNING, paymentHash = "010203")

        enterContactAmount(5_000u)
        confirmCurrentPayment()

        val plan = PaykitPaymentPlan(PaykitMethodAttempt.Rail.LIGHTNING, amountSats = 5_000u)
        verifyBlocking(paykitRequests) {
            payContact(eq(testPublicKey), eq(plan), eq(lightning.copy(amount = PaykitBitcoin.amount(5_000u))), any())
        }
        assertEquals("010203", sut.successSendUiState.value.paymentHashOrTxId)
    }

    @Test
    fun `the review of a contact's payment shows where the amount entered goes`() = test {
        balanceState.value = BalanceState(maxSendOnchainSats = 100_000u)
        openContact(private = { listOf(onchainDestination(1u)) })
        val forAmount = onchainDestination(5_000u).copy(payload = OTHER_REGTEST_ADDRESS, payloadHash = "cc")
        stubContactDestinations(private = { listOf(forAmount) })
        stubContactPaid(PaykitMethodAttempt.Rail.ONCHAIN, txid = "txid")

        enterContactAmount(5_000u)

        assertEquals(OTHER_REGTEST_ADDRESS, sut.sendUiState.value.address)
        verifyBlocking(paykitRequests) {
            contactDestinations(testPublicKey, PaykitBitcoin.amount(5_000u), isPublic = false, isEntered = true)
        }
        confirmCurrentPayment()
        verifyBlocking(paykitRequests) { payContact(any(), any(), eq(forAmount), any()) }
    }

    @Test
    fun `a contact that can't be paid the amount entered stays on the amount and says why`() = test {
        balanceState.value = BalanceState(maxSendOnchainSats = 100_000u)
        openContact(private = { listOf(onchainDestination(1u)) })
        stubContactDestinations(private = { refuse("no_destination") })

        sut.sendEffect.test {
            enterContactAmount(5_000u)
            expectNoEvents()
        }

        assertEquals(5_000uL, sut.sendUiState.value.amount)
        assertFalse(sut.sendUiState.value.isLoading)
        verify(toastManager).enqueue(check { assertEquals("ContactPaymentUnavailableToast", it.testTag) })
    }

    @Test
    fun `a contact's payment that would go elsewhere is reviewed again without a message, and never pays itself`() =
        test {
            for (code in listOf("destination_changed", "public_endpoint_changed", "conflict", "no_destination")) {
                clearInvocations(paykitRequests, toastManager)
                balanceState.value = BalanceState(maxSendOnchainSats = 100_000u)
                openContact(private = { listOf(onchainDestination(1u)) })
                enterContactAmount(5_000u)
                // The same endpoint with other details: only their hash tells them apart.
                val changed = onchainDestination(1u).copy(payload = OTHER_REGTEST_ADDRESS, payloadHash = "cc")
                stubContactDestinations(private = { listOf(changed) })
                whenever { payReviewedContact() }.thenReturn(PaykitPayment(PaykitPayResult.Refused(code), null))

                sut.sendEffect.test {
                    confirmCurrentPayment()
                    assertEquals(SendEffect.ReviewAgain, expectMostRecentItem(), code)
                }

                assertEquals(OTHER_REGTEST_ADDRESS, sut.sendUiState.value.address, code)
                assertEquals(5_000uL, sut.sendUiState.value.amount, code)
                verifyBlocking(paykitRequests) { payReviewedContact() }
                verify(toastManager, never()).enqueue(any())

                stubContactPaid(PaykitMethodAttempt.Rail.ONCHAIN, txid = "txid")
                confirmCurrentPayment()
                verifyBlocking(paykitRequests) {
                    payContact(any(), any(), eq(changed.copy(amount = PaykitBitcoin.amount(5_000u))), any())
                }
                sut.hideSheet()
                advanceUntilIdle()
            }
        }

    @Test
    fun `a contact's payment refused for the one before it says so and can be swiped again`() = test {
        balanceState.value = BalanceState(maxSendOnchainSats = 100_000u)
        openContact(private = { listOf(onchainDestination(1u)) })
        enterContactAmount(5_000u)
        whenever { payReviewedContact() }
            .thenReturn(PaykitPayment(PaykitPayResult.Refused("earlier_payment_unanswered"), null))

        sut.sendEffect.test {
            confirmCurrentPayment()
            assertEquals(SendEffect.ReviewAgain, expectMostRecentItem())
        }

        assertIs<Sheet.Send>(sut.currentSheet.value)
        verify(toastManager).enqueue(check { assertEquals("ContactPaymentPendingToast", it.testTag) })
        stubContactPaid(PaykitMethodAttempt.Rail.ONCHAIN, txid = "txid")
        confirmCurrentPayment()
        verifyBlocking(paykitRequests, times(2)) { payReviewedContact() }
    }

    @Test
    fun `a contact whose payment has no answer yet can't be picked for another one`() = test {
        for (isPaying in listOf(true, false)) {
            whenever(paykitRequests.isPayingContact(testPublicKey)).thenReturn(isPaying)
            val told = toldByToasts()

            openContact(private = { listOf(onchainDestination(1u)) })

            assertEquals(if (isPaying) listOf("ContactPaymentPendingToast") else emptyList(), told)
            assertEquals(!isPaying, sut.currentSheet.value is Sheet.Send)
        }
    }

    @Test
    fun `a contact's payment left open closes once the one before it may have gone out`() = test {
        balanceState.value = BalanceState(maxSendOnchainSats = 100_000u)
        val pending = PaykitPayResult.Outcome(PaymentOutcome.Pending("attempt"))
        val failed = PaykitPayResult.Outcome(PaymentOutcome.Failed("attempt", "message"))
        val endings = listOf(
            Triple(PAID, testPublicKey, emptyList()),
            Triple(pending, testPublicKey, listOf("ContactPaymentPendingToast")),
            Triple(PaykitPayResult.Pending, testPublicKey, listOf("ContactPaymentPendingToast")),
            Triple(failed, testPublicKey, null),
            Triple(PAID, OTHER_PUBLIC_KEY, null),
            Triple(pending, OTHER_PUBLIC_KEY, null),
        )
        for ((ending, next, toasts) in endings) {
            openContact(private = { listOf(onchainDestination(1u)) })
            enterContactAmount(5_000u)
            val answered = CompletableDeferred<Unit>()
            whenever { payReviewedContact() }.doSuspendableAnswer {
                answered.await()
                PaykitPayment(ending, paykitAttempt(PaykitMethodAttempt.Rail.ONCHAIN, txid = "txid"))
            }
            confirmCurrentPayment()
            sut.hideSheet()
            sut.openContactPayment(next)
            advanceUntilIdle()
            enterContactAmount(5_000u)
            assertIs<Sheet.Send>(sut.currentSheet.value)
            val told = toldByToasts()

            answered.complete(Unit)
            advanceUntilIdle()

            assertEquals(toasts.orEmpty(), told, "$ending, next: $next")
            assertEquals(toasts == null, sut.currentSheet.value is Sheet.Send, "$ending, next: $next")
            sut.hideSheet()
        }
    }

    @Test
    fun `a contact's payment refused once its Send closed or shows a link says that it was the contact's`() = test {
        whenever(context.getString(any())).thenReturn("text")
        whenever(context.getString(R.string.slashtags__error_pay_title)).thenReturn("Unable To Pay Contact")
        whenever { formatMoneyValue(any()) }.thenReturn("5 000")
        balanceState.value = BalanceState(maxSendOnchainSats = 100_000u)
        val refused = PaykitPayResult.Refused("dispatch_unavailable")
        val tooLow = PaykitRailNotSent("too low", PaykitPaymentFailure.BELOW_MINIMUM, minimumSats = 5_000u)
        val endings = listOf(Result.success(PaykitPayment(refused, null)), Result.failure(tooLow))
        for ((ending, isLinkOpen) in endings.flatMap { listOf(it to false, it to true) }) {
            val link = stubOnchainAmountScan(amountSats = 30_000u)
            openContact(private = { listOf(onchainDestination(1u)) })
            enterContactAmount(5_000u)
            val answered = CompletableDeferred<Unit>()
            whenever { payReviewedContact() }.doSuspendableAnswer {
                answered.await()
                ending.getOrThrow()
            }
            confirmCurrentPayment()
            val told = mutableListOf<Toast>()
            whenever(toastManager.enqueue(any())).thenAnswer {
                told += it.getArgument<Toast>(0)
            }

            sut.hideSheet()
            if (isLinkOpen) openLink(link)
            answered.complete(Unit)
            advanceUntilIdle()

            val toast = told.single()
            assertEquals("Unable To Pay Contact", toast.title)
            assertFalse(toast.interruptible)
            assertEquals(Toast.EarlierPayment(testPublicKey, 5_000u), toast.earlierPayment, "$ending")
            assertEquals(isLinkOpen, sut.currentSheet.value is Sheet.Send, "$ending, link: $isLinkOpen")
            sut.hideSheet()
        }
    }

    @Test
    fun `a contact's payment that needs another amount returns to the one entered`() = test {
        balanceState.value = BalanceState(maxSendOnchainSats = 100_000u)
        openContact(private = { listOf(onchainDestination(1u)) })
        enterContactAmount(5_000u)
        whenever { payReviewedContact() }.doSuspendableAnswer {
            balanceState.value = BalanceState(maxSendOnchainSats = 1_000u)
            PaykitPayment(PaykitPayResult.Refused("destination_changed"), null)
        }

        sut.sendEffect.test {
            confirmCurrentPayment()
            assertEquals(SendEffect.ReturnToAmount, expectMostRecentItem())
        }

        assertEquals(5_000uL, sut.sendUiState.value.amount)
    }

    private suspend fun TestScope.askAgainOnSavings(): CompletableDeferred<List<PaykitDestination>> {
        val asked = CompletableDeferred<List<PaykitDestination>>()
        balanceState.value = BalanceState(
            maxSendOnchainSats = 90_000u,
            maxSendLightningSats = 100_000u,
            totalOnchainSats = 91_000u,
        )
        whenever(lightningRepo.canWithdrawWithSpark(any())).thenReturn(true)
        whenever(lightningRepo.estimateMaxSendOnchain(any(), any(), anyOrNull())).thenReturn(Result.success(90_000uL))
        whenever { lightningRepo.estimateSendAllFee(any(), any(), anyOrNull()) }.thenReturn(Result.success(1_000uL))
        whenever { paykitRails.spendingOnchainQuote(any(), any(), any(), any()) }
            .thenReturn(PaykitSpendingQuote.Fee(300u, swapProvider = null))
        openContact(private = { listOf(onchainDestination(1u)) })
        sut.setSendEvent(SendEvent.AmountMax(90_000u))
        advanceUntilIdle()
        sut.setSendEvent(SendEvent.AmountContinue)
        advanceUntilIdle()
        sut.setSendEvent(SendEvent.PaymentMethodSelect(SendFundingSource.Spending))
        advanceUntilIdle()

        // Back on savings the maximum is another one, so Paykit is asked where it goes, and hasn't answered yet.
        whenever(lightningRepo.estimateMaxSendOnchain(any(), any(), anyOrNull())).thenReturn(Result.success(89_000uL))
        whenever { paykitRequests.contactDestinations(any(), any(), any(), any()) }
            .doSuspendableAnswer { asked.await() }
        sut.setSendEvent(SendEvent.PaymentMethodSelect(SendFundingSource.Savings))
        advanceUntilIdle()
        assertEquals(89_000uL, sut.sendUiState.value.amount)
        return asked
    }

    @Test
    fun `the swipe waits while paykit is asked where another balance pays a contact`() = test {
        val asked = askAgainOnSavings()
        assertFalse(sut.sendUiState.value.canSwipeToPay())

        asked.complete(listOf(onchainDestination(89_000u)))
        advanceUntilIdle()

        assertTrue(sut.sendUiState.value.canSwipeToPay())
    }

    @Test
    fun `a late answer for an earlier contact never changes the request opened meanwhile`() = test {
        val asked = askAgainOnSavings()
        usdtState.value = UsdtWalletState(balance = 50_000_000u)
        openRequest(
            incomingRequest(Amount("usd", "10.00")),
            onchainDestination(10_000u),
            usdtDestination(10_000_000u),
        )
        val reviewed = sut.sendUiState.value
        assertTrue(reviewed.paykitUsesUsdt)

        sut.sendEffect.test {
            asked.complete(listOf(onchainDestination(89_000u)))
            advanceUntilIdle()
            expectNoEvents()
        }

        assertEquals(reviewed, sut.sendUiState.value)
    }

    @Test
    fun `a contact's address that changed after the swipe is reviewed before it is paid`() = test {
        val asked = askAgainOnSavings()
        stubContactPaid(PaykitMethodAttempt.Rail.ONCHAIN, txid = "txid")
        swipeToPay()
        advanceUntilIdle()
        val changed = onchainDestination(89_000u).copy(payload = OTHER_REGTEST_ADDRESS)
        asked.complete(listOf(changed))
        advanceUntilIdle()
        acceptWarnings()

        sut.sendEffect.test {
            sut.setSendEvent(SendEvent.PayConfirmed)
            advanceUntilIdle()
            assertEquals(SendEffect.ReviewAgain, expectMostRecentItem())
        }
        verifyBlocking(paykitRequests, never()) { payReviewedContact() }

        confirmCurrentPayment()
        verifyBlocking(paykitRequests) { payContact(any(), any(), eq(changed), any()) }
    }

    @Test
    fun `a contact left with only a lightning endpoint is reviewed from spending`() = test {
        val bolt11 = "lnbcrt1onlylightning"
        stubLightningScan(bolt11, 0u)
        balanceState.value = BalanceState(maxSendOnchainSats = 100_000u, maxSendLightningSats = 100_000u)
        openContact(private = { listOf(onchainDestination(1u)) })
        enterContactAmount(5_000u)
        assertEquals(SendMethod.ONCHAIN, sut.sendUiState.value.payMethod)
        stubContactDestinations(private = { listOf(lightningDestination(bolt11, 1u)) })
        whenever { payReviewedContact() }
            .thenReturn(PaykitPayment(PaykitPayResult.Refused("destination_changed"), null))

        confirmCurrentPayment()

        assertEquals(SendMethod.LIGHTNING, sut.sendUiState.value.payMethod)
        assertEquals("", sut.sendUiState.value.address)
        assertTrue(sut.sendUiState.value.isAmountInputValid)
    }

    @Test
    fun `a contact's invoice for one amount is paid that amount from spending`() = test {
        val bolt11 = "lnbcrt1contactfixed"
        stubLightningScan(bolt11, 7_000u)
        balanceState.value = BalanceState(maxSendLightningSats = 100_000u)
        openContact(private = { listOf(lightningDestination(bolt11, 1u)) })

        assertEquals(SendRoute.Amount, assertIs<Sheet.Send>(sut.currentSheet.value).route)
        assertEquals(7_000uL, sut.sendUiState.value.amount)
        assertTrue(sut.sendUiState.value.isAmountInputValid)
        assertFalse(sut.sendUiState.value.isAmountEditable)

        stubContactPaid(PaykitMethodAttempt.Rail.LIGHTNING, paymentHash = "010203")
        sut.setSendEvent(SendEvent.AmountContinue)
        advanceUntilIdle()
        confirmCurrentPayment()

        verifyBlocking(paykitRequests) {
            payContact(any(), any(), eq(lightningDestination(bolt11, 7_000u)), any())
        }
    }

    @Test
    fun `everything in savings goes to a contact as one send of all`() = test {
        val onchain = onchainDestination(1u)
        balanceState.value = BalanceState(maxSendOnchainSats = 90_000u, totalOnchainSats = 91_000u)
        whenever(lightningRepo.estimateMaxSendOnchain(any(), any(), anyOrNull())).thenReturn(Result.success(90_000uL))
        whenever { lightningRepo.estimateSendAllFee(any(), any(), anyOrNull()) }.thenReturn(Result.success(1_000uL))
        openContact(private = { listOf(onchain) })
        stubContactPaid(PaykitMethodAttempt.Rail.ONCHAIN, txid = "txid")

        sut.setSendEvent(SendEvent.AmountMax(90_000u))
        advanceUntilIdle()
        // The exact maximum lands on the review, after Paykit was asked for the estimate.
        whenever(lightningRepo.estimateMaxSendOnchain(any(), any(), anyOrNull())).thenReturn(Result.success(89_000uL))
        sut.setSendEvent(SendEvent.AmountContinue)
        advanceUntilIdle()
        assertEquals(89_000uL, sut.sendUiState.value.amount)
        confirmCurrentPayment()

        val plans = argumentCaptor<PaykitPaymentPlan>()
        verifyBlocking(paykitRequests) {
            payContact(any(), plans.capture(), eq(onchain.copy(amount = PaykitBitcoin.amount(89_000u))), any())
        }
        assertTrue(plans.lastValue.sendMax)
        assertEquals(89_000uL, plans.lastValue.amountSats)
    }

    @Test
    fun `a pubky saved since its review is no longer paid at its public address`() = test {
        balanceState.value = BalanceState(maxSendOnchainSats = 100_000u)
        openContact(
            private = { refuse("waiting_for_list") },
            public = { listOf(onchainDestination(1u).copy(isPublic = true)) },
        )
        enterContactAmount(5_000u)
        clearInvocations(paykitRequests)
        whenever { paykitRequests.isContact(testPublicKey) }.thenReturn(true)
        whenever { payReviewedContact() }
            .thenReturn(PaykitPayment(PaykitPayResult.Refused("destination_changed"), null))

        confirmCurrentPayment()

        verify(toastManager).enqueue(check { assertEquals("ContactPaymentUnavailableToast", it.testTag) })
        verifyBlocking(paykitRequests, never()) { contactDestinations(any(), any(), eq(true), any()) }

        // Once its own details came, the payment is reviewed again with those.
        val own = onchainDestination(1u).copy(payload = OTHER_REGTEST_ADDRESS)
        stubContactDestinations(private = { listOf(own) })
        confirmCurrentPayment()
        assertEquals(OTHER_REGTEST_ADDRESS, sut.sendUiState.value.address)
        assertEquals(5_000uL, sut.sendUiState.value.amount)
    }

    @Test
    fun `a contact whose apps send no private lists any more is reviewed again at its public address`() = test {
        val public = onchainDestination(1u).copy(payload = OTHER_REGTEST_ADDRESS, isPublic = true)
        balanceState.value = BalanceState(maxSendOnchainSats = 100_000u)
        whenever { paykitRequests.isContact(testPublicKey) }.thenReturn(true)
        openContact(private = { listOf(onchainDestination(1u)) })
        enterContactAmount(5_000u)
        clearInvocations(toastManager)
        stubContactDestinations(private = { refuse("no_private_lists") }, public = { listOf(public) })
        whenever { payReviewedContact() }.thenReturn(PaykitPayment(PaykitPayResult.Refused("no_private_lists"), null))

        sut.sendEffect.test {
            confirmCurrentPayment()
            assertEquals(SendEffect.ReviewAgain, expectMostRecentItem())
        }

        assertEquals(OTHER_REGTEST_ADDRESS, sut.sendUiState.value.address)
        assertEquals(5_000uL, sut.sendUiState.value.amount)
        verify(toastManager, never()).enqueue(any())

        stubContactPaid(PaykitMethodAttempt.Rail.ONCHAIN, txid = "txid")
        confirmCurrentPayment()
        verifyBlocking(paykitRequests) {
            payContact(any(), any(), eq(public.copy(amount = PaykitBitcoin.amount(5_000u))), any())
        }
    }

    @Test
    fun `a contact reviewed at its public address stays public when its details are read again`() = test {
        val before = onchainDestination(1u).copy(isPublic = true)
        val after = before.copy(payload = OTHER_REGTEST_ADDRESS)
        balanceState.value = BalanceState(maxSendOnchainSats = 100_000u)
        openContact(private = { refuse("waiting_for_list") }, public = { listOf(before) })
        enterContactAmount(5_000u)
        clearInvocations(paykitRequests)
        stubContactDestinations(private = { listOf(onchainDestination(1u)) }, public = { listOf(after) })
        whenever { payReviewedContact() }
            .thenReturn(PaykitPayment(PaykitPayResult.Refused("destination_changed"), null))

        confirmCurrentPayment()

        assertEquals(OTHER_REGTEST_ADDRESS, sut.sendUiState.value.address)
        assertEquals(5_000uL, sut.sendUiState.value.amount)
        verifyBlocking(paykitRequests, never()) { contactDestinations(any(), any(), eq(false), any()) }

        stubContactPaid(PaykitMethodAttempt.Rail.ONCHAIN, txid = "txid")
        confirmCurrentPayment()
        verifyBlocking(paykitRequests) {
            payContact(any(), any(), eq(after.copy(amount = PaykitBitcoin.amount(5_000u))), any())
        }
    }

    @Test
    fun `only a contact paid without a request may be quoted a swap`() = test {
        balanceState.value = BalanceState(maxSendLightningSats = 100_000u)
        whenever { paykitRails.spendingOnchainQuote(any(), any(), any(), any()) }
            .thenReturn(PaykitSpendingQuote.Fee(300u, swapProvider = null))

        openRequest(incomingRequest(), onchainDestination(2_000u))
        verifyBlocking(paykitRails) { spendingOnchainQuote(any(), any(), eq(testPublicKey), isRequest = eq(true)) }
        sut.hideSheet()
        advanceUntilIdle()
        clearInvocations(paykitRails)

        reviewContactFromSpending(PaykitSpendingQuote.Fee(300u, swapProvider = "provider"))
        verifyBlocking(paykitRails) { spendingOnchainQuote(any(), any(), eq(testPublicKey), isRequest = eq(false)) }
    }

    @Test
    fun `the review names the provider of a swap when it is a contact`() = test {
        val provider = PubkyProfile.placeholder(testPublicKey).copy(name = "Swapper")
        namedContacts.value = listOf(provider)

        reviewContactFromSpending(PaykitSpendingQuote.Fee(300u, swapProvider = testPublicKey.removePrefix("pubky")))

        assertEquals("Swapper", sut.sendUiState.value.spendingOnchain?.swapProviderName)
    }

    @Test
    fun `a contact whose reviewed way changed is reviewed again and paid only after a new swipe`() = test {
        val changes = listOf(
            PaykitSpendingQuote.Fee(300u, swapProvider = "provider") to PaykitPaymentFailure.ROUTE_CHANGED,
            PaykitSpendingQuote.Fee(351u, swapProvider = null) to PaykitPaymentFailure.ROUTE_CHANGED,
            PaykitSpendingQuote.Fee(351u, swapProvider = "other") to PaykitPaymentFailure.BALANCE_TOO_LOW,
            PaykitSpendingQuote.Fee(352u, swapProvider = "other") to PaykitPaymentFailure.FEE_CHANGED,
        )
        reviewContactFromSpending(PaykitSpendingQuote.Fee(300u, swapProvider = null))
        for ((quote, failure) in changes) {
            clearInvocations(toastManager)
            stubContactFailed(failure)
            whenever { paykitRails.spendingOnchainQuote(any(), any(), any(), any()) }.thenReturn(quote)

            sut.sendEffect.test {
                confirmCurrentPayment()
                assertEquals(SendEffect.ReviewAgain, expectMostRecentItem())
            }

            val reviewed = PaykitRouteUi.SpendingOnchain(quote.sats, quote.swapProvider)
            assertEquals(reviewed, sut.sendUiState.value.spendingOnchain)
            assertTrue(sut.sendUiState.value.canSwipeToPay())
            verify(toastManager).enqueue(any())
        }

        stubContactPaid(PaykitMethodAttempt.Rail.ONCHAIN, txid = "txid")
        clearInvocations(paykitRequests)
        confirmCurrentPayment()

        val plans = argumentCaptor<PaykitPaymentPlan>()
        verifyBlocking(paykitRequests) { payContact(any(), plans.capture(), any<PaykitDestination>(), any()) }
        assertEquals("other" to 352uL, plans.lastValue.swapProvider to plans.lastValue.spendingFeeCapSats)
    }

    @Test
    fun `the swipe waits while a contact's fee from spending is quoted`() = test {
        val quote = CompletableDeferred<PaykitSpendingQuote>()
        balanceState.value = BalanceState(maxSendOnchainSats = 100_000u, maxSendLightningSats = 100_000u)
        whenever(lightningRepo.canWithdrawWithSpark(any())).thenReturn(true)
        whenever { paykitRails.spendingOnchainQuote(any(), any(), any(), any()) }.doSuspendableAnswer { quote.await() }
        openContact(private = { listOf(onchainDestination(1u)) })
        enterContactAmount(5_000u)
        sut.setSendEvent(SendEvent.PaymentMethodSelect(SendFundingSource.Spending))
        advanceUntilIdle()
        assertFalse(sut.sendUiState.value.canSwipeToPay())

        quote.complete(PaykitSpendingQuote.Fee(300u, swapProvider = null))
        advanceUntilIdle()

        assertTrue(sut.sendUiState.value.canSwipeToPay())
    }

    @Test
    fun `a spending fee quoted after the swipe is reviewed before a contact is paid`() = test {
        val quote = CompletableDeferred<PaykitSpendingQuote>()
        balanceState.value = BalanceState(maxSendOnchainSats = 100_000u, maxSendLightningSats = 100_000u)
        whenever(lightningRepo.canWithdrawWithSpark(any())).thenReturn(true)
        whenever { paykitRails.spendingOnchainQuote(any(), any(), any(), any()) }.doSuspendableAnswer { quote.await() }
        openContact(private = { listOf(onchainDestination(1u)) })
        enterContactAmount(5_000u)
        stubContactPaid(PaykitMethodAttempt.Rail.ONCHAIN, txid = "txid")
        sut.setSendEvent(SendEvent.PaymentMethodSelect(SendFundingSource.Spending))
        advanceUntilIdle()
        swipeToPay()
        advanceUntilIdle()
        quote.complete(PaykitSpendingQuote.Fee(300u, swapProvider = null))
        advanceUntilIdle()

        sut.sendEffect.test {
            sut.setSendEvent(SendEvent.PayConfirmed)
            advanceUntilIdle()
            assertEquals(SendEffect.ReviewAgain, expectMostRecentItem())
        }
        verifyBlocking(paykitRequests, never()) { payReviewedContact() }

        confirmCurrentPayment()
        verifyBlocking(paykitRequests) {
            payContact(any(), check { assertEquals(300uL, it.spendingFeeCapSats) }, any<PaykitDestination>(), any())
        }
    }

    @Test
    fun `closing send while continue quotes a contact's fee frees the next send`() = test {
        val quote = holdSpendingQuote()
        openContact(private = { listOf(onchainDestination(1u)) })
        enterContactAmount(5_000u)
        assertTrue(sut.sendUiState.value.isLoading)

        assertNextSendPaysOnce(quote)
    }

    @Test
    fun `closing send while a picked balance quotes a contact's fee frees the next send`() = test {
        val quote = holdSpendingQuote(savings = 100_000u)
        openContact(private = { listOf(onchainDestination(1u)) })
        sut.setSendEvent(SendEvent.PaymentMethodSelect(SendFundingSource.Savings))
        advanceUntilIdle()
        enterContactAmount(5_000u)
        sut.setSendEvent(SendEvent.PaymentMethodSelect(SendFundingSource.Spending))
        advanceUntilIdle()
        assertTrue(sut.sendUiState.value.isLoading)

        assertNextSendPaysOnce(quote)
    }

    @Test
    fun `an amount typed while continue quotes a contact's fee gets a quote of its own`() = test {
        val quote = holdSpendingQuote()
        openContact(private = { listOf(onchainDestination(1u)) })

        sut.sendEffect.test {
            enterContactAmount(5_000u)
            assertAnotherAmountIsQuotedAlone(quote)
            expectNoEvents()

            sut.setSendEvent(SendEvent.AmountContinue)
            advanceUntilIdle()
            assertEquals(SendEffect.NavigateToConfirm, expectMostRecentItem())
        }
        assertEquals(PaykitRouteUi.SpendingOnchain(400u), sut.sendUiState.value.spendingOnchain)
        assertEquals(400L, sut.sendUiState.value.lightningFeeSats)
    }

    @Test
    fun `an amount typed while a picked balance quotes a contact's fee gets a quote of its own`() = test {
        val quote = holdSpendingQuote(savings = 100_000u)
        openContact(private = { listOf(onchainDestination(1u)) })
        sut.setSendEvent(SendEvent.PaymentMethodSelect(SendFundingSource.Savings))
        sut.setSendEvent(SendEvent.AmountChange(5_000u))
        advanceUntilIdle()

        sut.sendEffect.test {
            sut.setSendEvent(SendEvent.PaymentMethodSelect(SendFundingSource.Spending))
            advanceUntilIdle()
            assertAnotherAmountIsQuotedAlone(quote)
            expectNoEvents()
            assertEquals(SendMethod.LIGHTNING, sut.sendUiState.value.payMethod)

            sut.setSendEvent(SendEvent.AmountContinue)
            advanceUntilIdle()
            assertEquals(SendEffect.NavigateToConfirm, expectMostRecentItem())
        }
        assertEquals(PaykitRouteUi.SpendingOnchain(400u), sut.sendUiState.value.spendingOnchain)
    }

    @Test
    fun `a balance picked while continue quotes a contact's fee takes the quote's place`() = test {
        val quote = holdSpendingQuote(savings = 100_000u)
        openContact(private = { listOf(onchainDestination(1u)) })
        sut.setSendEvent(SendEvent.PaymentMethodSelect(SendFundingSource.Spending))
        advanceUntilIdle()

        sut.sendEffect.test {
            enterContactAmount(5_000u)
            assertTrue(sut.sendUiState.value.isLoading)
            sut.setSendEvent(SendEvent.PaymentMethodSelect(SendFundingSource.Savings))
            advanceUntilIdle()
            assertEquals(SendMethod.ONCHAIN, sut.sendUiState.value.payMethod)
            assertFalse(sut.sendUiState.value.isLoading)

            quote.complete(PaykitSpendingQuote.Fee(300u, swapProvider = null))
            advanceUntilIdle()
            expectNoEvents()
        }
        assertEquals(5_000uL, sut.sendUiState.value.amount)
        assertNull(sut.sendUiState.value.spendingOnchain)
    }

    @Test
    fun `the amount reported again while continue quotes a contact's fee is paid at that fee`() = test {
        val quote = holdSpendingQuote()
        val onchain = onchainDestination(1u)
        openContact(private = { listOf(onchain) })

        sut.sendEffect.test {
            enterContactAmount(5_000u)
            sut.setSendEvent(SendEvent.AmountChange(5_000u))
            advanceUntilIdle()
            quote.complete(PaykitSpendingQuote.Fee(300u, swapProvider = null))
            advanceUntilIdle()
            assertEquals(SendEffect.NavigateToConfirm, expectMostRecentItem())
        }
        stubContactPaid(PaykitMethodAttempt.Rail.ONCHAIN, txid = "txid")
        confirmCurrentPayment()

        verifyBlocking(paykitRequests) {
            payContact(
                any(),
                check { assertEquals(5_000uL to 300uL, it.amountSats to it.spendingFeeCapSats) },
                eq(onchain.copy(amount = PaykitBitcoin.amount(5_000u))),
                any(),
            )
        }
    }

    @Test
    fun `a refused amount reported again can be continued`() = test {
        val quote = holdSpendingQuote()
        openContact(private = { listOf(onchainDestination(1u)) })
        enterContactAmount(5_000u)
        quote.complete(PaykitSpendingQuote.NoRoute)
        advanceUntilIdle()
        assertFalse(sut.sendUiState.value.isAmountInputValid)

        sut.setSendEvent(SendEvent.AmountChange(5_000u))
        advanceUntilIdle()

        assertTrue(sut.sendUiState.value.isAmountInputValid)
    }

    @Test
    fun `a picked balance left before its quote begins asks for none`() = test {
        val restore = CompletableDeferred<Boolean>()
        holdSpendingQuote(savings = 100_000u)
        openContact(private = { listOf(onchainDestination(1u)) })
        sut.setSendEvent(SendEvent.PaymentMethodSelect(SendFundingSource.Savings))
        sut.setSendEvent(SendEvent.AmountChange(5_000u))
        advanceUntilIdle()
        clearInvocations(paykitRails)
        whenever(backupRepo.hasPendingWalletRestore()).doSuspendableAnswer { restore.await() }
        sut.setSendEvent(SendEvent.PaymentMethodSelect(SendFundingSource.Spending))
        advanceUntilIdle()
        assertEquals(SendMethod.LIGHTNING, sut.sendUiState.value.payMethod)

        sut.setSendEvent(SendEvent.AmountChange(7_000u))
        restore.complete(false)
        advanceUntilIdle()

        verifyBlocking(paykitRails, never()) { spendingOnchainQuote(any(), any(), any(), any()) }
        assertEquals(7_000uL, sut.sendUiState.value.amount)
        assertTrue(sut.sendUiState.value.isAmountInputValid)
        assertFalse(sut.sendUiState.value.isLoading)
    }

    @Test
    fun `leaving amount ends the quote continue waits for`() = test {
        val leaves = listOf({ sut.onAmountLeft() }, { sut.setSendEvent(SendEvent.AmountReset) })
        for (leave in leaves) {
            val quote = holdSpendingQuote()
            openContact(private = { listOf(onchainDestination(1u)) })

            sut.sendEffect.test {
                enterContactAmount(5_000u)
                assertTrue(sut.sendUiState.value.isLoading)
                cancelAndIgnoreRemainingEvents()
            }
            sut.sendEffect.test {
                leave()
                advanceUntilIdle()
                assertFalse(sut.sendUiState.value.isLoading)

                quote.complete(PaykitSpendingQuote.Fee(300u, swapProvider = null))
                advanceUntilIdle()
                expectNoEvents()
            }
            assertNull(sut.sendUiState.value.spendingOnchain)
            assertNull(sut.sendUiState.value.lightningFeeSats)
            sut.hideSheet()
            advanceUntilIdle()
        }
        verify(toastManager, never()).enqueue(any())
    }

    @Test
    fun `a new quote after a refused swipe goes on when amount leaves the back stack`() = test {
        reviewContactFromSpending(PaykitSpendingQuote.Fee(300u, swapProvider = null))
        stubContactFailed(PaykitPaymentFailure.FEE_CHANGED)
        val quote = holdSpendingQuote()

        sut.sendEffect.test {
            confirmCurrentPayment()
            sut.onAmountLeft()
            quote.complete(PaykitSpendingQuote.Fee(350u, swapProvider = null))
            advanceUntilIdle()
            assertEquals(SendEffect.ReviewAgain, expectMostRecentItem())
        }
        assertEquals(PaykitRouteUi.SpendingOnchain(350u), sut.sendUiState.value.spendingOnchain)
    }

    private fun holdSpendingQuote(savings: ULong = 0u): CompletableDeferred<PaykitSpendingQuote> {
        val quote = CompletableDeferred<PaykitSpendingQuote>()
        balanceState.value = BalanceState(maxSendOnchainSats = savings, maxSendLightningSats = 100_000u)
        whenever(lightningRepo.canWithdrawWithSpark(any())).thenReturn(true)
        whenever { paykitRails.spendingOnchainQuote(any(), any(), any(), any()) }.doSuspendableAnswer { quote.await() }
        return quote
    }

    /** Closes the send that waits for [quote] and pays a request in the next one, which the late quote leaves alone. */
    private suspend fun TestScope.assertNextSendPaysOnce(quote: CompletableDeferred<PaykitSpendingQuote>) {
        val bolt11 = "lnbcrt1nextsend"
        stubLightningScan(bolt11, 2_000u)
        sut.hideSheet()
        advanceUntilIdle()
        openRequest(incomingRequest(id = 2), lightningDestination(bolt11))
        stubPaid(PaykitMethodAttempt.Rail.LIGHTNING, paymentHash = "hash")
        assertTrue(sut.sendUiState.value.canSwipeToPay())

        confirmCurrentPayment()
        verifyBlocking(paykitRequests) { payReviewedRequest() }

        quote.complete(PaykitSpendingQuote.Fee(300u, swapProvider = null))
        advanceUntilIdle()
        verifyBlocking(paykitRequests) { payReviewedRequest() }
        verifyBlocking(paykitRequests, never()) { payReviewedContact() }
        assertEquals("hash", sut.successSendUiState.value.paymentHashOrTxId)
    }

    /** Types another amount than the one [quote] is for, which ends that quote and shows nothing of it. */
    private suspend fun TestScope.assertAnotherAmountIsQuotedAlone(quote: CompletableDeferred<PaykitSpendingQuote>) {
        whenever { paykitRails.spendingOnchainQuote(any(), eq(7_000u), any(), any()) }
            .thenReturn(PaykitSpendingQuote.Fee(400u, swapProvider = null))
        assertTrue(sut.sendUiState.value.isLoading)

        sut.setSendEvent(SendEvent.AmountChange(7_000u))
        advanceUntilIdle()
        assertEquals(7_000uL, sut.sendUiState.value.amount)
        assertFalse(sut.sendUiState.value.isLoading)
        assertTrue(sut.sendUiState.value.isAmountInputValid)

        quote.complete(PaykitSpendingQuote.Fee(300u, swapProvider = null))
        advanceUntilIdle()
        assertNull(sut.sendUiState.value.spendingOnchain)
        assertNotEquals(300L, sut.sendUiState.value.lightningFeeSats)
        assertEquals(7_000uL, sut.sendUiState.value.amount)
    }

    @Test
    fun `a contact spending can't pay any way any more is told why`() = test {
        reviewContactFromSpending(PaykitSpendingQuote.Fee(300u, swapProvider = null))
        stubContactFailed(PaykitPaymentFailure.WITHDRAWAL_SETTLING)
        whenever(context.getString(R.string.wallet__send_paykit_withdrawal_settling__description))
            .thenReturn("Settling")
        whenever { paykitRails.spendingOnchainQuote(any(), any(), any(), any()) }
            .thenReturn(PaykitSpendingQuote.WithdrawalSettling)

        sut.sendEffect.test {
            confirmCurrentPayment()
            assertEquals("Settling", assertIs<SendEffect.NavigateToError>(expectMostRecentItem()).failure.message)
        }
        verify(toastManager, never()).enqueue(any())
    }

    @Test
    fun `a contact's payment that failed keeps the entered amount and the tags for a retry`() = test {
        val onchain = onchainDestination(1u)
        balanceState.value = BalanceState(maxSendOnchainSats = 100_000u)
        openContact(private = { listOf(onchain) })
        enterContactAmount(5_000u)
        sut.addTagToSelected("Lunch")
        val failed = PaykitPayResult.Outcome(PaymentOutcome.Failed("attempt", "message"))
        whenever { payReviewedContact() }
            .thenReturn(PaykitPayment(failed, paykitAttempt(PaykitMethodAttempt.Rail.ONCHAIN)))
        confirmCurrentPayment()

        sut.retryContactPayment()
        advanceUntilIdle()

        assertEquals(5_000uL, sut.sendUiState.value.amount)
        assertEquals(listOf("Lunch"), sut.sendUiState.value.selectedTags)
        stubContactPaid(PaykitMethodAttempt.Rail.ONCHAIN, txid = "txid")
        confirmCurrentPayment()
        assertEquals("txid", sut.successSendUiState.value.paymentHashOrTxId)
        verifyBlocking(paykitRequests, times(2)) {
            payContact(any(), any(), eq(onchain.copy(amount = PaykitBitcoin.amount(5_000u))), any())
        }
    }

    @Test
    fun `a mixed contact opens on spending when it covers the lnurl minimum`() = test {
        balanceState.value = BalanceState(maxSendLightningSats = 5_000u, maxSendOnchainSats = 100_000u)

        openContact(private = { listOf(limitedLnurlDestination(), onchainDestination(1u)) })

        assertEquals(SendMethod.LIGHTNING, sut.sendUiState.value.payMethod)
        assertEquals(0uL, sut.sendUiState.value.amount)
    }

    @Test
    fun `a mixed contact opens on savings when spending is below the lnurl minimum`() = test {
        balanceState.value = BalanceState(maxSendLightningSats = 4_999u, maxSendOnchainSats = 100_000u)

        openContact(private = { listOf(limitedLnurlDestination(), onchainDestination(1u)) })

        assertEquals(SendMethod.ONCHAIN, sut.sendUiState.value.payMethod)
    }

    @Test
    fun `an lnurl that never tells its limits leaves a contact's other way, and alone can't be checked`() = test {
        val unchecked = "Can't check this contact's details now."
        whenever(context.getString(R.string.wallet__payment_request_identity_unconfirmed)).thenReturn(unchecked)
        balanceState.value = BalanceState(maxSendLightningSats = 5_000u, maxSendOnchainSats = 100_000u)
        val lnurl = limitedLnurlDestination()
        val silent = CompletableDeferred<Unit>()
        whenever { coreService.decode(lnurl.payload) }.doSuspendableAnswer {
            withContext(NonCancellable) { silent.await() }
            throw AppError("Too late")
        }

        try {
            openContact(private = { listOf(lnurl) })
            verify(toastManager).enqueue(check { assertEquals(unchecked, it.description) })
            assertNull(sut.currentSheet.value)
            clearInvocations(toastManager)

            openContact(private = { listOf(lnurl, onchainDestination(1u)) })
            assertEquals(SendRoute.Amount, assertIs<Sheet.Send>(sut.currentSheet.value).route)
            assertEquals(SendMethod.ONCHAIN, sut.sendUiState.value.payMethod)
            verify(toastManager, never()).enqueue(any())

            sut.hideSheet()
            advanceUntilIdle()
            openRequest(incomingRequest(), lnurl)
            assertNull(sut.currentSheet.value)
            verify(toastManager).enqueue(check { assertEquals("PaymentRequestContactToast", it.testTag) })
        } finally {
            silent.complete(Unit)
        }
    }

    @Test
    fun `a contact with an lnurl and usdt opens on spending when it covers the lnurl minimum`() = test {
        balanceState.value = BalanceState(maxSendLightningSats = 5_000u)
        usdtState.value = UsdtWalletState(balance = 50_000_000u)

        openContact(private = { listOf(limitedLnurlDestination(), usdtDestination(1u)) })

        assertFalse(sut.sendUiState.value.paykitUsesUsdt)
        assertEquals(SendMethod.LIGHTNING, sut.sendUiState.value.payMethod)
    }

    @Test
    fun `a mixed contact below its lnurl minimum is paid on-chain from spending`() = test {
        balanceState.value = BalanceState(maxSendLightningSats = 100_000u)
        openContact(private = { listOf(limitedLnurlDestination(), onchainDestination(1u)) })
        whenever(lightningRepo.canWithdrawWithSpark(any())).thenReturn(true)
        whenever { paykitRails.spendingOnchainQuote(eq(REGTEST_ADDRESS), eq(2_000u), any(), any()) }
            .thenReturn(PaykitSpendingQuote.Fee(300u, swapProvider = null))
        sut.setSendEvent(SendEvent.PaymentMethodSelect(SendFundingSource.Spending))
        advanceUntilIdle()

        sut.setSendEvent(SendEvent.AmountChange(2_000u))
        advanceUntilIdle()
        assertTrue(sut.sendUiState.value.isAmountInputValid, "spark covers what the lnurl minimum refuses")
        sut.sendEffect.test {
            sut.setSendEvent(SendEvent.AmountContinue)
            advanceUntilIdle()

            assertEquals(SendEffect.NavigateToConfirm, expectMostRecentItem())
        }

        assertEquals(PaykitRouteUi.SpendingOnchain(feeSats = 300u), sut.sendUiState.value.spendingOnchain)
        verify(toastManager, never()).enqueue(any())
    }

    @Test
    fun `an amount outside the limits of a contact's lnurl that nothing else pays names the limit`() = test {
        whenever(context.getString(R.string.wallet__lnurl_pay__error_min__description)).thenReturn("Min {amount}")
        whenever(formatMoneyValue(5_000uL)).thenReturn("5000")
        balanceState.value = BalanceState(maxSendLightningSats = 200_000u)
        openContact(private = { listOf(limitedLnurlDestination()) })

        val refusals = listOf(2_000uL to "LnurlPayAmountTooLowToast", 150_000uL to "LnurlPayAmountTooHighToast")
        for ((sats, toast) in refusals) {
            clearInvocations(toastManager)
            enterContactAmount(sats)

            verify(toastManager).enqueue(check { assertEquals(toast, it.testTag) })
            assertEquals(SendRoute.Amount, assertIs<Sheet.Send>(sut.currentSheet.value).route)
        }
    }

    @Test
    fun `of two details a contact lists for one way to pay, the one shown is paid, in whichever order`() = test {
        val lnurls = listOf(limitedLnurlDestination("lnurl1first"), limitedLnurlDestination("lnurl1second"))
        val invoices = listOf("lnbcrt1first", "lnbcrt1second").onEach { stubLightningScan(it, 0u) }
            .map { lightningDestination(it, 1u) }
        val addresses = listOf(REGTEST_ADDRESS, OTHER_REGTEST_ADDRESS).map { onchainDestination(1u).copy(payload = it) }
        whenever(lightningRepo.canSend(any())).thenReturn(true)
        val orders = listOf(lnurls, invoices, addresses).flatMap { listOf(it to it, it to it.reversed()) }

        for ((ways, waysForAmount) in orders) {
            val isOnchain = ways === addresses
            balanceState.value = BalanceState(
                maxSendLightningSats = if (isOnchain) 0u else 100_000u,
                maxSendOnchainSats = if (isOnchain) 100_000u else 0u,
            )
            stubContactPaid(if (isOnchain) PaykitMethodAttempt.Rail.ONCHAIN else PaykitMethodAttempt.Rail.LIGHTNING)
            openContact(private = { ways })
            stubContactDestinations(private = { waysForAmount })
            enterContactAmount(6_000u)

            val shown = shownPayload()
            assertEquals(waysForAmount.first().payload, shown)
            clearInvocations(paykitRequests)
            confirmCurrentPayment()

            verifyBlocking(paykitRequests) { payContact(any(), any(), argThat { payload == shown }, any()) }
            sut.hideSheet()
            advanceUntilIdle()
        }
    }

    @Test
    fun `an lnurl replaced while it refused the amount is not shown for the one paid`() = test {
        whenever(context.getString(R.string.wallet__lnurl_pay__error_min__description)).thenReturn("Min {amount}")
        whenever(formatMoneyValue(5_000uL)).thenReturn("5000")
        balanceState.value = BalanceState(maxSendLightningSats = 200_000u)
        openContact(private = { listOf(limitedLnurlDestination("lnurl1first")) })
        val replacement = limitedLnurlDestination("lnurl1second")
        stubContactDestinations(private = { listOf(replacement) })
        stubContactPaid(PaykitMethodAttempt.Rail.LIGHTNING, paymentHash = "010203")

        enterContactAmount(2_000u)
        assertEquals(SendRoute.Amount, assertIs<Sheet.Send>(sut.currentSheet.value).route)
        enterContactAmount(6_000u)

        assertEquals(replacement.payload, shownPayload())
        confirmCurrentPayment()
        verifyBlocking(paykitRequests) {
            payContact(any(), any(), eq(replacement.copy(amount = PaykitBitcoin.amount(6_000u))), any())
        }
    }

    @Test
    fun `a contact's addresses that change places before the swipe are reviewed again`() = test {
        val ways = listOf(onchainDestination(1u), onchainDestination(1u).copy(payload = OTHER_REGTEST_ADDRESS))
        balanceState.value = BalanceState(maxSendOnchainSats = 90_000u, totalOnchainSats = 91_000u)
        whenever(lightningRepo.estimateMaxSendOnchain(any(), any(), anyOrNull())).thenReturn(Result.success(90_000uL))
        whenever { lightningRepo.estimateSendAllFee(any(), any(), anyOrNull()) }.thenReturn(Result.success(1_000uL))
        openContact(private = { ways })
        stubContactPaid(PaykitMethodAttempt.Rail.ONCHAIN, txid = "txid")
        sut.setSendEvent(SendEvent.AmountMax(90_000u))
        advanceUntilIdle()
        // The exact maximum lands on the review, so the swipe asks Paykit once more.
        whenever(lightningRepo.estimateMaxSendOnchain(any(), any(), anyOrNull())).thenReturn(Result.success(89_000uL))
        sut.setSendEvent(SendEvent.AmountContinue)
        advanceUntilIdle()
        assertEquals(REGTEST_ADDRESS, sut.sendUiState.value.address)
        stubContactDestinations(private = { ways.reversed() })

        sut.sendEffect.test {
            confirmCurrentPayment()
            assertEquals(SendEffect.ReviewAgain, expectMostRecentItem())
        }

        assertEquals(OTHER_REGTEST_ADDRESS, sut.sendUiState.value.address)
        verifyBlocking(paykitRequests, never()) { payReviewedContact() }
        confirmCurrentPayment()
        verifyBlocking(paykitRequests) {
            payContact(any(), any(), argThat { payload == OTHER_REGTEST_ADDRESS }, any())
        }
    }

    private fun shownPayload(): String? = sut.sendUiState.value.run {
        if (payMethod == SendMethod.ONCHAIN) return address
        (lnurl as? LnurlParams.LnurlPay)?.data?.uri ?: decodedInvoice?.bolt11
    }

    @Test
    fun `a savings payment to a mixed contact below its lnurl minimum sends on-chain without the lnurl`() = test {
        val onchain = onchainDestination(1u)
        balanceState.value = BalanceState(maxSendLightningSats = 100_000u, maxSendOnchainSats = 100_000u)
        openContact(private = { listOf(limitedLnurlDestination(), onchain) })
        stubContactPaid(PaykitMethodAttempt.Rail.ONCHAIN, txid = "txid")
        sut.setSendEvent(SendEvent.PaymentMethodSelect(SendFundingSource.Savings))
        advanceUntilIdle()

        enterContactAmount(2_000u)
        confirmCurrentPayment()

        verifyBlocking(paykitRequests) {
            payContact(any(), any(), eq(onchain.copy(amount = PaykitBitcoin.amount(2_000u))), any())
        }
    }

    @Test
    fun `a contact with every endpoint is paid from the asset picked on the amount screen`() = test {
        val bolt11 = "lnbcrt1contactamountless"
        val usdt = usdtDestination(1u)
        stubLightningScan(bolt11, amountSats = 0u)
        balanceState.value = BalanceState(maxSendOnchainSats = 100_000u, maxSendLightningSats = 100_000u)
        usdtState.value = UsdtWalletState(balance = 50_000_000u)
        openContact(private = { listOf(lightningDestination(bolt11, 1u), onchainDestination(1u), usdt) })
        assertEquals(
            listOf(SendFundingSource.Savings, SendFundingSource.Spending, SendFundingSource.Usdt),
            sut.sendUiState.value.fundingOptions.map { it.source }.filter { it !is SendFundingSource.Hardware },
        )

        sut.setSendEvent(SendEvent.PaymentMethodSelect(SendFundingSource.Usdt))
        advanceUntilIdle()
        sut.onUsdtAmountChange("5")
        sut.sendEffect.test {
            sut.setSendEvent(SendEvent.AmountContinue)
            assertEquals(SendEffect.NavigateToUsdtReview, awaitItem())
        }
        assertFalse(sut.sendUiState.value.canSwitchConfirmFundingSource)
        whenever { payReviewedContact() }.thenReturn(PaykitPayment(PaykitPayResult.Pending, null))
        sut.sendPaykitUsdt(usdtQuote(amount = 5_000_000u, maximumFee = 20u))

        val plan = PaykitPaymentPlan(
            rail = PaykitMethodAttempt.Rail.USDT,
            usdtUnits = 5_000_000u,
            usdtFeeCap = 20u,
            usdtQuoteId = "quote",
        )
        verifyBlocking(paykitRequests) {
            payContact(eq(testPublicKey), eq(plan), eq(usdt.copy(amount = PaykitUsdtProfile.amount(5_000_000u))), any())
        }
    }

    @Test
    fun `an amount of a contact changed or left while it is looked up is told no failure`() = test {
        balanceState.value = BalanceState(maxSendLightningSats = 100_000u)
        usdtState.value = UsdtWalletState(balance = 50_000_000u)
        val lnurl = limitedLnurlDestination()
        val lookups = listOf<Triple<PaykitDestination, () -> Unit, () -> Unit>>(
            Triple(lnurl, { sut.setSendEvent(SendEvent.AmountChange(6_000u)) }) {
                sut.setSendEvent(SendEvent.AmountChange(7_000u))
            },
            Triple(lnurl, { sut.setSendEvent(SendEvent.AmountChange(6_000u)) }, sut::onAmountLeft),
            Triple(usdtDestination(1u), { sut.onUsdtAmountChange("5") }) { sut.onUsdtAmountChange("6") },
            Triple(usdtDestination(1u), { sut.onUsdtAmountChange("5") }, sut::onAmountLeft),
        )

        for ((destination, enter, leave) in lookups) {
            openContact(private = { listOf(destination) })
            enter()
            advanceUntilIdle()
            val answer = CompletableDeferred<Unit>()
            whenever { paykitRequests.contactDestinations(any(), any(), any(), any()) }.doSuspendableAnswer {
                answer.await()
                refuse("wait_ended")
            }
            sut.setSendEvent(SendEvent.AmountContinue)
            sut.setSendEvent(SendEvent.AmountContinue)
            runCurrent()
            leave()
            runCurrent()
            answer.complete(Unit)
            advanceUntilIdle()

            verify(toastManager, never()).enqueue(any())
            assertFalse(sut.sendUiState.value.isLoading)
            sut.hideSheet()
            advanceUntilIdle()
        }
    }

    @Test
    fun `a contact's usdt payment that would go elsewhere is quoted and approved again`() = test {
        val changed = usdtDestination(1u).copy(payload = OTHER_USDT_ADDRESS, payloadHash = "cc")
        usdtState.value = UsdtWalletState(balance = 50_000_000u)
        openContact(private = { listOf(usdtDestination(1u)) })
        sut.onUsdtAmountChange("5")
        sut.setSendEvent(SendEvent.AmountContinue)
        advanceUntilIdle()
        stubContactDestinations(private = { listOf(changed) })
        whenever { payReviewedContact() }
            .thenReturn(PaykitPayment(PaykitPayResult.Refused("destination_changed"), null))

        val changedError = assertFailsWith<PaykitPaymentChangedError> {
            sut.sendPaykitUsdt(usdtQuote(amount = 5_000_000u, maximumFee = 20u))
        }

        assertFalse(changedError.leavesReview)
        assertEquals(OTHER_USDT_ADDRESS, sut.sendUiState.value.usdtRecipient)
        assertEquals("5", sut.sendUiState.value.paykitAmount)
        verifyBlocking(paykitRequests) { payReviewedContact() }
        verify(toastManager, never()).enqueue(any())
    }

    @Test
    fun `a contact's usdt payment isn't quoted again while where it goes now can't be read`() = test {
        usdtState.value = UsdtWalletState(balance = 50_000_000u)
        openContact(private = { listOf(usdtDestination(1u)) })
        sut.onUsdtAmountChange("5")
        sut.setSendEvent(SendEvent.AmountContinue)
        advanceUntilIdle()
        stubContactDestinations(private = { refuse("no_destination") })
        whenever { payReviewedContact() }
            .thenReturn(PaykitPayment(PaykitPayResult.Refused("destination_changed"), null))

        // An error keeps the review from asking for a quote by itself.
        assertFailsWith<PaykitPaymentRefusedError> {
            sut.sendPaykitUsdt(usdtQuote(amount = 5_000_000u, maximumFee = 20u))
        }

        assertIs<Sheet.Send>(sut.currentSheet.value)
        verify(toastManager).enqueue(check { assertEquals("ContactPaymentUnavailableToast", it.testTag) })
    }

    @Test
    fun `hardware mixed contact uses only its onchain endpoint`() = test {
        val bolt11 = "lnbcrt1contactfixed"
        stubLightningScan(bolt11, amountSats = 0u)
        whenever(hwWalletRepo.maxSpendableFunding(any(), any(), any())).thenReturn(Result.success(48_000uL))
        stubContactDestinations(
            private = { listOf(lightningDestination(bolt11, 1u), onchainDestination(1u), usdtDestination(1u)) },
        )
        sut.setIsAuthenticated(true)
        sut.showSheet(Sheet.Send(hardwareWalletId = HARDWARE_WALLET_ID))
        advanceUntilIdle()

        sut.openContactPayment(testPublicKey)
        advanceUntilIdle()

        assertEquals(HARDWARE_WALLET_ID, sut.sendUiState.value.hardwareWalletId)
        assertEquals(SendMethod.ONCHAIN, sut.sendUiState.value.payMethod)
        assertEquals(REGTEST_ADDRESS, sut.sendUiState.value.address)
        assertFalse(sut.sendUiState.value.paykitUsesUsdt)
        assertNull(sut.sendUiState.value.decodedInvoice)
        assertNull(sut.sendUiState.value.usdtRecipient)
    }

    @Test
    fun `a contact's address that changed before a hardware wallet's transaction goes out is signed anew`() = test {
        hwWallets.value = persistentListOf(hardwareWallet(fundingBalanceSats = 50_000uL))
        whenever { hwWalletRepo.estimateFundingMiningFee(any(), any(), any(), any()) }.thenReturn(Result.success(250uL))
        whenever { hwWalletRepo.maxSpendableFunding(any(), any(), any()) }.thenReturn(Result.success(48_000uL))
        stubContactDestinations(private = { listOf(onchainDestination(1u)) })
        sut.setIsAuthenticated(true)
        sut.showSheet(Sheet.Send(hardwareWalletId = HARDWARE_WALLET_ID))
        advanceUntilIdle()
        sut.openContactPayment(testPublicKey)
        advanceUntilIdle()
        enterContactAmount(5_000u)
        val signed = HwFundingSignedTx(signedTx, miningFeeSats = 250u, feeRate = 3u, totalSpent = 5_150u)
        // A maximum follows its fee, so Paykit is asked where that amount goes.
        setSendState(sut.sendUiState.value.copy(amount = 4_900u))

        stubContactDestinations(private = { refuse("transport") })
        assertEquals(HwRequestPayment.NotSent, sut.payRequestWithHardware(signed))
        assertEquals(REGTEST_ADDRESS, sut.sendUiState.value.address)

        stubContactDestinations(private = { listOf(onchainDestination(1u).copy(payload = OTHER_REGTEST_ADDRESS)) })
        assertEquals(HwRequestPayment.Changed, sut.payRequestWithHardware(signed))
        assertEquals(OTHER_REGTEST_ADDRESS, sut.sendUiState.value.address)
        verifyBlocking(paykitRequests, never()) { payReviewedContact() }
    }

    @Test
    fun `a contact that can't be paid says why and opens nothing`() = test {
        openContact(private = { refuse("waiting_for_list_clock_behind") }, public = { listOf(onchainDestination(1u)) })

        assertNull(sut.currentSheet.value)
        assertNull(sut.openingContact.value)
        verify(toastManager).enqueue(check { assertEquals("ContactPaymentUnavailableToast", it.testTag) })
        verifyBlocking(paykitRequests, never()) { contactDestinations(any(), any(), eq(true), any()) }
    }

    @Test
    fun `leaving the screen a contact was picked on drops its payment`() = test {
        val details = CompletableDeferred<List<PaykitDestination>>()
        whenever { paykitRequests.contactDestinations(any(), any(), any(), any()) }
            .doSuspendableAnswer { details.await() }
        sut.setIsAuthenticated(true)
        sut.openContactPayment(testPublicKey)
        runCurrent()
        assertEquals(testPublicKey, sut.openingContact.value)

        sut.cancelContactPaymentOpening()
        details.complete(listOf(onchainDestination(1u)))
        advanceUntilIdle()

        assertNull(sut.openingContact.value)
        assertNull(sut.currentSheet.value)
    }

    @Test
    fun `a contact's payment still opening is dropped once its identity is gone`() = test {
        val details = CompletableDeferred<List<PaykitDestination>>()
        whenever { paykitRequests.contactDestinations(any(), any(), any(), any()) }
            .doSuspendableAnswer { details.await() }
        sut.setIsAuthenticated(true)
        sut.openContactPayment(testPublicKey)
        runCurrent()
        assertEquals(testPublicKey, sut.openingContact.value)

        adoptedSourceLost.value = true
        advanceUntilIdle()
        details.complete(listOf(onchainDestination(1u)))
        advanceUntilIdle()

        assertNull(sut.openingContact.value)
        assertNull(sut.currentSheet.value)
    }

    @Test
    fun `an app locked while a contact's payment opens shows neither the payment nor why it can't open`() = test {
        for (opened in listOf(Result.success(listOf(onchainDestination(1u))), Result.failure(Exception("refused")))) {
            val details = CompletableDeferred<List<PaykitDestination>>()
            whenever { paykitRequests.contactDestinations(any(), any(), any(), any()) }
                .doSuspendableAnswer { details.await() }
            sut.setIsAuthenticated(true)
            sut.openContactPayment(testPublicKey)
            runCurrent()

            sut.setIsAuthenticated(false)
            runCurrent()
            sut.setIsAuthenticated(true)
            opened.fold(details::complete, details::completeExceptionally)
            advanceUntilIdle()

            assertNull(sut.openingContact.value)
            assertNull(sut.currentSheet.value)
            verify(toastManager, never()).enqueue(any())
        }
    }

    /** An LNURL of the contact that takes 5,000 to 100,000 sats. */
    private fun limitedLnurlDestination(lnurl: String = "lnurl1limited"): PaykitDestination {
        val callback = "https://example.com/callback"
        val data = LnurlPayData(lnurl, callback, 5_000_000uL, 100_000_000uL, "[]", null, false, null)
        whenever { coreService.decode(lnurl) }.thenReturn(Scanner.LnurlPay(data))
        whenever { lightningRepo.canSend(any()) }.thenReturn(true)
        return paykitDestination(PaykitBitcoin.LIGHTNING_LNURL, lnurl, PaykitBitcoin.amount(1uL))
    }

    private fun stubContactDestinations(
        private: () -> List<PaykitDestination>,
        public: () -> List<PaykitDestination> = { refuse("no_destination") },
    ) {
        whenever { paykitRequests.contactDestinations(any(), any(), any(), any()) }.thenAnswer {
            val amount = it.getArgument<Amount>(1)
            val ways = if (it.getArgument<Boolean>(2)) public() else private()
            // Each way costs what it was asked for, in the asset it pays.
            if (it.getArgument(3)) ways.priced(amount) else ways
        }
    }

    private fun List<PaykitDestination>.priced(amount: Amount) =
        filter { it.amount.asset == amount.asset }.map { it.copy(amount = amount) }

    private fun TestScope.openContact(
        private: () -> List<PaykitDestination>,
        public: () -> List<PaykitDestination> = { refuse("no_destination") },
    ) {
        stubContactDestinations(private, public)
        sut.setIsAuthenticated(true)
        sut.openContactPayment(testPublicKey)
        advanceUntilIdle()
    }

    private fun TestScope.enterContactAmount(sats: ULong) {
        sut.setSendEvent(SendEvent.AmountChange(sats))
        advanceUntilIdle()
        sut.setSendEvent(SendEvent.AmountContinue)
        advanceUntilIdle()
    }

    private suspend fun PaykitWalletRequests.payReviewedContact() =
        payContact(any(), any(), any<PaykitDestination>(), any())

    private suspend fun payReviewedContact() = paykitRequests.payReviewedContact()

    private fun TestScope.reviewContactFromSpending(quote: PaykitSpendingQuote) {
        balanceState.value = BalanceState(maxSendLightningSats = 100_000u)
        whenever(lightningRepo.canWithdrawWithSpark(any())).thenReturn(true)
        whenever { paykitRails.spendingOnchainQuote(any(), any(), any(), any()) }.thenReturn(quote)
        openContact(private = { listOf(onchainDestination(1u)) })
        sut.setSendEvent(SendEvent.PaymentMethodSelect(SendFundingSource.Spending))
        advanceUntilIdle()
        enterContactAmount(5_000u)
        clearInvocations(toastManager)
    }

    private fun stubContactFailed(failure: PaykitPaymentFailure) {
        val failed = PaykitPayResult.Outcome(PaymentOutcome.Failed("attempt", "message"))
        val attempt = paykitAttempt(PaykitMethodAttempt.Rail.ONCHAIN).copy(viaSpending = true, failure = failure)
        whenever { payReviewedContact() }.thenReturn(PaykitPayment(failed, attempt))
    }

    private fun stubContactPaid(rail: PaykitMethodAttempt.Rail, paymentHash: String? = null, txid: String? = null) {
        whenever { payReviewedContact() }.thenReturn(PaykitPayment(PAID, paykitAttempt(rail, paymentHash, txid)))
    }

    private fun usd(value: String) = ConvertedAmount(
        value = value.toBigDecimal(),
        formatted = value,
        symbol = "$",
        currency = "USD",
        flag = "",
        sats = 0L,
    )

    private val signedTx: String
        get() = requireNotNull(javaClass.getResourceAsStream("/hardware-signed-transaction.hex"))
            .bufferedReader().readText().trim()

    /** What Paykit answers for a request another wallet paid or pays, with the message for it. */
    private val paidBefore = mapOf(
        "already_paid" to "AllowanceRequestPaidToast",
        "being_handled_by_other_wallet" to "PaymentRequestPendingToast",
    )

    /** What Paykit answers for a request that is over without a payment, with the message for it. */
    private val requestEnded = mapOf(
        "deadline_passed" to "PaymentRequestExpiredToast",
        "cancelled" to "PaymentRequestUnavailableToast",
        "rejected" to "PaymentRequestUnavailableToast",
        "not_found" to "PaymentRequestUnavailableToast",
    )

    private class Refusal(
        val code: String,
        val result: PaykitPayResult = PaykitPayResult.Refused(code),
    ) : AppError("refused")

    private fun refuse(code: String): Nothing = throw Refusal(code)

    private suspend fun PaykitWalletRequests.payReviewedRequest() = pay(any(), any(), any<PaykitDestination>(), any())

    private suspend fun payReviewedRequest() = paykitRequests.payReviewedRequest()

    private fun paidPlan(): PaykitPaymentPlan {
        val plans = argumentCaptor<PaykitPaymentPlan>()
        verifyBlocking(paykitRequests) { pay(any(), plans.capture(), any<PaykitDestination>(), any()) }
        return plans.lastValue
    }

    // What pays a request is told only once the node runs, which a test that needs it off stubs itself.
    private fun stubDestinations(destinations: () -> List<PaykitDestination>) {
        lightningState.update { it.copy(nodeLifecycleState = NodeLifecycleState.Running) }
        whenever { paykitRequests.destinations(any(), anyOrNull()) }.thenAnswer { destinations() }
    }

    private fun TestScope.openRequest(request: PaykitIncomingRequest, vararg destinations: PaykitDestination) {
        stubDestinations { destinations.toList() }
        sut.setIsAuthenticated(true)
        sut.openPaymentRequest(request)
        advanceUntilIdle()
    }

    private fun stubSyncedSavings() {
        val synced = LightningState(nodeLifecycleState = NodeLifecycleState.Running, lastSuccessfulSyncAt = 1L)
        whenever(lightningRepo.lightningState).thenReturn(MutableStateFlow(synced))
    }

    private suspend fun TestScope.openRequestOnHardware(request: PaykitIncomingRequest, sats: ULong) {
        hwWallets.value = persistentListOf(hardwareWallet(fundingBalanceSats = 50_000uL))
        whenever { hwWalletRepo.estimateFundingMiningFee(any(), any(), any(), any()) }.thenReturn(Result.success(250uL))
        whenever { hwWalletRepo.maxSpendableFunding(any(), any(), any()) }.thenReturn(Result.success(48_000uL))
        balanceState.value = BalanceState(maxSendOnchainSats = 100_000u)
        openRequest(request, onchainDestination(sats))
        sut.setSendEvent(SendEvent.PaymentMethodSelect(SendFundingSource.Hardware(HARDWARE_WALLET_ID)))
        advanceUntilIdle()
        clearInvocations(toastManager)
    }

    private fun stubPaid(rail: PaykitMethodAttempt.Rail, paymentHash: String? = null, txid: String? = null) {
        whenever { payReviewedRequest() }.thenReturn(PaykitPayment(PAID, paykitAttempt(rail, paymentHash, txid)))
    }

    private fun paykitAttempt(rail: PaykitMethodAttempt.Rail, paymentHash: String? = null, txid: String? = null) =
        PaykitMethodAttempt(
            attemptId = "attempt",
            endpoint = "endpoint",
            payload = "payload",
            amountValue = "0.00002",
            rail = rail,
            createdAtMs = 0L,
            paymentHash = paymentHash,
            txid = txid,
        )

    private fun incomingRequest(amount: Amount = PaykitBitcoin.amount(2_000u), id: Byte = 1) = PaykitIncomingRequest(
        id = RequestId(ByteArray(32), ByteArray(32) { id }),
        payee = testPublicKey,
        amount = amount,
        note = "",
        createdAtMs = 0L,
        expiresAtMs = null,
        status = PaykitIncomingRequest.Status.PAYABLE,
        manualOnly = false,
    )

    private fun lightningDestination(bolt11: String, sats: ULong = 2_000u) =
        paykitDestination(PaykitBitcoin.LIGHTNING_BOLT11, bolt11, PaykitBitcoin.amount(sats))

    private fun onchainDestination(sats: ULong) =
        paykitDestination(PaykitBitcoin.onchainIdentifiers().first(), REGTEST_ADDRESS, PaykitBitcoin.amount(sats))

    private fun usdtDestination(units: ULong) =
        paykitDestination(PaykitUsdtProfile.IDENTIFIER, USDT_ADDRESS, PaykitUsdtProfile.amount(units))

    private fun usdtQuote(amount: ULong, maximumFee: ULong) = UsdtQuote(
        id = "quote",
        recipient = USDT_ADDRESS,
        destination = UsdtDestination.ARBITRUM,
        bridgeProvider = null,
        amount = amount,
        receivedAmount = amount,
        maximumFee = maximumFee,
        expiresAt = 0u,
    )

    private fun paykitDestination(endpoint: String, payload: String, amount: Amount) =
        PaykitDestination(appId = "aa", endpoint = endpoint, payload = payload, payloadHash = "bb", amount = amount)

    // endregion
}

private const val SAMROCK_SETUP_URL =
    "https://btcpay.example.com/plugins/store/samrock/protocol?setup=btc-chain&otp=secret"

/** Stands in for the epoch second a seed restore began. */
private const val RESTORE_STARTED_AT = 1_700_000_000L
private const val HARDWARE_WALLET_ID = "trezor:wallet"
private const val OTHER_HARDWARE_WALLET_ID = "trezor:other"
private val RETAINED_RETRY = HwRetainedSendStatus.Retry(feeRate = 7uL, miningFeeSats = 300uL)
private const val RETAINED_AMOUNT_SATS = 50_000uL
private val NEAR_MAX_RETAINED = HwRetainedSend(
    walletId = HARDWARE_WALLET_ID,
    address = REGTEST_ADDRESS,
    amountSats = 13_085_910uL,
    serializedTx = "00",
    miningFeeSats = 450uL,
    feeRate = 1uL,
    totalSpent = 13_086_360uL,
    retryWasRefused = false,
    observed = false,
)
private const val REGTEST_ADDRESS = "bcrt1qs04g2ka4pr9s3mv73nu32tvfy7r3cxd27wkyu8"
private const val OTHER_PUBLIC_KEY = "pubky8um71us3fyw6h8wbcxb5ar3rwusy1a6u49956ikzojg3gcwd1dty"
private const val OTHER_REGTEST_ADDRESS = "bcrt1qw508d6qejxtdg4y5r3zarvary0c5xw7kygt080"
private const val PREPARED_FEE_ADDRESS = "bcrt1qpreparedfee"
private const val OWN_NODE_ID = "02abababababababababababababababababababababababababababababababab"
private const val TEST_SEND_BOLT11 = "lnbcrt1testsend"
private const val USDT_ADDRESS = "0x1111111111111111111111111111111111111111"
private const val OTHER_USDT_ADDRESS = "0x2222222222222222222222222222222222222222"
private val PAID = PaykitPayResult.Outcome(PaymentOutcome.Paid("attempt", "message"))
private const val FOREIGN_NODE_ID = "03cdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcd"
