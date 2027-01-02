package to.bitkit.repositories

import androidx.datastore.core.DataStore
import breez_sdk_spark.AutoOptimizationEvent
import breez_sdk_spark.BitcoinAddressDetails
import breez_sdk_spark.Bolt11InvoiceDetails
import breez_sdk_spark.ClaimDeferredReason
import breez_sdk_spark.ClaimDepositOutcome
import breez_sdk_spark.ClaimDepositQuote
import breez_sdk_spark.DepositInfo
import breez_sdk_spark.FeePolicy
import breez_sdk_spark.FetchClaimDepositQuoteResponse
import breez_sdk_spark.GetInfoResponse
import breez_sdk_spark.ImportUnilateralExitStateResponse
import breez_sdk_spark.Payment
import breez_sdk_spark.PaymentDetails
import breez_sdk_spark.PaymentMethod
import breez_sdk_spark.PaymentStatus
import breez_sdk_spark.PaymentType
import breez_sdk_spark.PrepareSendPaymentResponse
import breez_sdk_spark.SdkEvent
import breez_sdk_spark.SdkException
import breez_sdk_spark.SendOnchainFeeQuote
import breez_sdk_spark.SendOnchainSpeedFeeQuote
import breez_sdk_spark.SendPaymentMethod
import breez_sdk_spark.SparkHtlcDetails
import breez_sdk_spark.SparkHtlcStatus
import breez_sdk_spark.SyncError
import com.synonym.bitkitcore.AccountUtxo
import com.synonym.bitkitcore.Activity
import com.synonym.bitkitcore.LightningActivity
import com.synonym.bitkitcore.OnchainActivity
import com.synonym.bitkitcore.PaykitEndpoint
import com.synonym.bitkitcore.PaymentState
import com.synonym.bitkitcore.ServiceRouteLeg
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.lightningdevkit.ldknode.Event
import org.lightningdevkit.ldknode.PaymentDirection
import org.lightningdevkit.ldknode.PaymentKind
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.argThat
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.atLeast
import org.mockito.kotlin.atLeastOnce
import org.mockito.kotlin.clearInvocations
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.eq
import org.mockito.kotlin.inOrder
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyBlocking
import org.mockito.kotlin.whenever
import to.bitkit.data.AppCacheData
import to.bitkit.data.CacheStore
import to.bitkit.data.PaykitSwapHold
import to.bitkit.data.SettingsData
import to.bitkit.data.SettingsStore
import to.bitkit.data.SparkPayoutChain
import to.bitkit.data.SparkSendAttempt
import to.bitkit.di.RepoModule
import to.bitkit.env.Env
import to.bitkit.ext.create
import to.bitkit.ext.debitSat
import to.bitkit.ext.paykitSats
import to.bitkit.ext.scopedActivityId
import to.bitkit.models.QuickPayLedger
import to.bitkit.models.QuickPayLedgerRecord
import to.bitkit.models.QuickPayRecordPhase
import to.bitkit.models.SparkExitBackupV1
import to.bitkit.models.WalletScope
import to.bitkit.services.CoreService
import to.bitkit.services.NodeServiceFgState
import to.bitkit.services.OnchainService
import to.bitkit.services.SparkError
import to.bitkit.services.SparkEvent
import to.bitkit.services.SparkService
import to.bitkit.services.paykit.PaykitBitcoin
import to.bitkit.services.paykit.PaykitHoldPayer
import to.bitkit.services.paykit.PaykitJsonFile
import to.bitkit.services.paykit.PaykitPaymentFailure
import to.bitkit.services.paykit.PaykitRailInDoubt
import to.bitkit.services.paykit.PaykitRailNotSent
import to.bitkit.services.paykit.PaykitRailOnchainSend
import to.bitkit.services.paykit.PaykitRailOnchainSends
import to.bitkit.services.paykit.PaykitRailOnchainStatus
import to.bitkit.services.paykit.PaykitSpendingOnchain
import to.bitkit.services.paykit.PaykitSpendingQuote
import to.bitkit.test.BaseUnitTest
import to.bitkit.test.FakeWatchGuardState
import to.bitkit.test.InMemoryDataStore
import to.bitkit.test.UsdtSpendingFixtures
import to.bitkit.test.connectionRecoveryFixture
import to.bitkit.utils.AppError
import to.bitkit.utils.ServiceError
import to.bitkit.wearlink.LinkGuards
import to.bitkit.wearlink.OpenSend
import java.io.File
import java.io.IOException
import java.math.BigInteger
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.cancellation.CancellationException
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import com.synonym.bitkitcore.PaymentType as ActivityPaymentType
import org.lightningdevkit.ldknode.PaymentDetails as NodePaymentDetails
import org.lightningdevkit.ldknode.PaymentStatus as NodePaymentStatus

@OptIn(ExperimentalCoroutinesApi::class)
class SparkRepoTest : BaseUnitTest() {
    private companion object {
        const val ADDRESS = "bcrt1qsavings"

        /** How many turns a Spark list read yields to a retry starting its send. */
        const val RETRY_TURNS = 100
    }

    private val sparkService = mock<SparkService>()
    private val activityRepo = mock<ActivityRepo>()
    private val sparkEvents = MutableSharedFlow<SparkEvent>()
    private val cacheData = MutableStateFlow(AppCacheData())
    private val cacheStore = mock<CacheStore> { on { data } doReturn cacheData }
    private val pendingPaymentRepo = PendingPaymentRepo()
    private val onchainService = mock<OnchainService>()
    private val coreService = mock<CoreService> { on { onchain } doReturn onchainService }
    private val contactResolver = mock<PrivatePaykitContactResolver>()
    private val payoutChain = mock<SparkPayoutChain>()
    private val settingsStore = mock<SettingsStore> { on { data } doReturn flowOf(SettingsData()) }
    private val watchGuards = FakeWatchGuardState()
    private val connectionRecovery = connectionRecoveryFixture(settingsStore)
    private var now = Instant.fromEpochSeconds(1_800_000_000)

    /** The Spark operators' answer to a send status fetch; unreachable unless a test says otherwise. */
    private var sendStatus: () -> PaymentStatus? = { throw IllegalStateException("operators unreachable") }
    private val clock = object : Clock {
        override fun now() = this@SparkRepoTest.now
    }

    private fun createSut(
        cacheStore: CacheStore = this.cacheStore,
        activityRepo: ActivityRepo = this.activityRepo,
    ) = SparkRepo(
        bgDispatcher = testDispatcher,
        sparkService = sparkService,
        activityRepo = { activityRepo },
        cacheStore = cacheStore,
        pendingPaymentRepo = pendingPaymentRepo,
        clock = clock,
        coreService = { coreService },
        settingsStore = settingsStore,
        contactResolver = { contactResolver },
        payoutChain = payoutChain,
        watchGuards = watchGuards,
        nodeServiceFgState = NodeServiceFgState(),
        connectionRecovery = connectionRecovery,
    )

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Before
    fun setUp() {
        Env.initAppStoragePath(tempFolder.root.absolutePath)
        whenever { sparkService.getInfo() }.thenReturn(info(0uL))
        whenever { sparkService.listUnclaimedDeposits() }.thenReturn(emptyList())
        whenever { sparkService.listPayments() }.thenReturn(emptyList())
        whenever(sparkService.events).thenReturn(sparkEvents)
        whenever { sparkService.connect(any(), any()) }.thenReturn(true)
        whenever { activityRepo.getActivity(any(), any()) }.thenReturn(Result.success(null))
        whenever { activityRepo.upsertActivity(any()) }.thenReturn(Result.success(Unit))
        whenever { activityRepo.failPendingLightningSend(any()) }.thenReturn(Result.success(null))
        whenever(sparkService.isSupported).thenReturn(true)
        whenever(sparkService.networkName).thenReturn("regtest")
        whenever(sparkService.sendKey(any(), any())).thenAnswer {
            "${it.getArgument<String>(0)}-${it.getArgument<Int>(1)}"
        }
        whenever { sparkService.lightningSendStatus(any()) }.thenAnswer { sendStatus() }
        whenever { cacheStore.update(any()) }.thenAnswer {
            val transform = it.getArgument<(AppCacheData) -> AppCacheData>(0)
            cacheData.update(transform)
        }
    }

    @Test
    fun `an invoice spark creates is remembered as the wallet's own until it expires`() = test {
        val store = CacheStore(InMemoryDataStore(AppCacheData()), clock)
        val created = now.epochSeconds.toULong()
        val details = mock<Bolt11InvoiceDetails> {
            on { paymentHash } doReturn "AB12"
            on { timestamp } doReturn created
            on { expiry } doReturn 3_600uL
        }
        whenever { sparkService.receiveBolt11(null, "", 3_600u) }.thenReturn("lnbcrt1own")
        whenever { sparkService.invoiceDetails("lnbcrt1own") }.thenReturn(details)
        whenever { sparkService.carriesOwnSparkAddress(any()) }.thenReturn(false)
        val sut = createSut(cacheStore = store)

        assertEquals("lnbcrt1own", sut.createInvoice(null, "", 3_600u).getOrThrow())

        assertEquals(mapOf("ab12" to now.epochSeconds + 3_600), store.data.first().sparkOwnInvoices)
        assertTrue(sut.isOwnInvoice("lnbcrt1own", "ab12"))
        assertFalse(sut.isOwnInvoice("lnbcrt1other", "cd34"))

        now += 3_600.seconds
        assertFalse(sut.isOwnInvoice("lnbcrt1own", "ab12"))
    }

    @Test
    fun `an invoice spark's parser cannot read is not handed out`() = test {
        whenever { sparkService.receiveBolt11(null, "", 3_600u) }.thenReturn("lnbcrt1own")
        whenever { sparkService.invoiceDetails("lnbcrt1own") }.thenReturn(null)
        val sut = createSut(cacheStore = CacheStore(InMemoryDataStore(AppCacheData()), clock))

        assertIs<SparkError.InvoiceUnreadable>(sut.createInvoice(null, "", 3_600u).exceptionOrNull())
    }

    @Test
    fun `an invoice is refused as the wallet's own while its remembered invoices cannot be read`() = test {
        val store = mock<CacheStore>()
        whenever { store.hasSparkOwnInvoice(any(), any()) }.doSuspendableAnswer { throw IOException("disk") }
        whenever { sparkService.carriesOwnSparkAddress(any()) }.thenReturn(false)
        val sut = createSut(cacheStore = store)

        assertTrue(sut.isOwnInvoice("lnbcrt1other", "cd34"))
    }

    @Test
    fun `an invoice is not counted as spark made while its remembered invoices cannot be read`() = test {
        val store = mock<CacheStore>()
        whenever { store.hasSparkOwnInvoice(any(), any()) }.doSuspendableAnswer { throw IOException("disk") }
        whenever { sparkService.carriesOwnSparkAddress(any()) }.thenReturn(false)
        val sut = createSut(cacheStore = store)

        assertFalse(sut.madeInvoice("lnbcrt1other", "cd34"))
    }

    @Test
    fun `an invoice that carries this wallet's spark address is its own without being remembered`() = test {
        whenever { sparkService.carriesOwnSparkAddress("lnbcrt1hint") }.thenReturn(true)
        whenever { sparkService.carriesOwnSparkAddress("lnbcrt1other") }.thenReturn(false)
        val sut = createSut(cacheStore = CacheStore(InMemoryDataStore(AppCacheData()), clock))

        assertTrue(sut.isOwnInvoice("lnbcrt1hint", "ab12"))
        assertFalse(sut.isOwnInvoice("lnbcrt1other", "cd34"))
    }

    @Test
    fun `an invoice the paired watch created is the wallet's own, and a watch set that cannot be read is not`() =
        test {
            whenever { sparkService.carriesOwnSparkAddress(any()) }.thenReturn(false)
            val sut = createSut(cacheStore = CacheStore(InMemoryDataStore(AppCacheData()), clock))
            watchGuards.invoices = setOf("ab12")

            assertTrue(sut.isOwnInvoice("lnbcrt1watch", "AB12"))
            assertFalse(sut.isOwnInvoice("lnbcrt1other", "cd34"))

            watchGuards.failure = IllegalStateException("disk")
            assertFalse(sut.isOwnInvoice("lnbcrt1watch", "AB12"))
        }

    @Test
    fun `a remembered invoice is the wallet's own while spark is not connected`() = test {
        val store = CacheStore(InMemoryDataStore(AppCacheData()), clock)
        store.addSparkOwnInvoice("ab12", now.epochSeconds + 60, now.epochSeconds)
        whenever { sparkService.carriesOwnSparkAddress(any()) }.doSuspendableAnswer { throw SparkError.NotConnected() }
        val sut = createSut(cacheStore = store)

        assertTrue(sut.isOwnInvoice("lnbcrt1own", "AB12"))
        assertFalse(sut.isOwnInvoice("lnbcrt1other", "cd34"))
    }

    @Test
    fun `imports a restored exit backup once Spark connects`() = test {
        whenever { sparkService.importExitState(any()) }.thenReturn(ImportUnilateralExitStateResponse(2u, 0u, 0u, 0u))
        val sut = createSut()

        sut.restoreExitBackup(SparkExitBackupV1(createdAt = 1, network = "regtest", exitState = "state"), 0)
            .getOrThrow()
        verify(sparkService, never()).importExitState(any())

        whenever(sparkService.isConnected).thenReturn(true)
        sut.start(0).getOrThrow()

        verify(sparkService).importExitState("state")
        assertFalse(File(Env.sparkExitRestorePath(0)).exists())
    }

    @Test
    fun `an exit quote waits for a leaf optimization and the counter-swap of one cut short`() = test {
        whenever(sparkService.isConnected).thenReturn(true)
        val sut = createSut()
        sut.start(0).getOrThrow()
        clearInvocations(sparkService)
        sparkEvents.emit(SdkEvent.AutoOptimization(AutoOptimizationEvent.Started(3u)))

        val settled = async { sut.settleForExit() }
        runCurrent()
        verify(sparkService, never()).syncWallet()

        // Cut short: the SDK claims its counter-swap on a sync only after a 300 s grace.
        sparkEvents.emit(SdkEvent.AutoOptimization(AutoOptimizationEvent.Cancelled))
        advanceTimeBy(5.minutes)
        runCurrent()
        verify(sparkService, never()).syncWallet()

        advanceTimeBy(1.minutes)
        settled.await().getOrThrow()
        verify(sparkService).syncWallet()
    }

    @Test
    fun `a failed start is flagged until the next start begins`() = test {
        val retryConnects = CompletableDeferred<Unit>()
        whenever { sparkService.connect(0) }
            .thenThrow(IllegalStateException("offline"))
            .doSuspendableAnswer {
                retryConnects.await()
                true
            }
        val sut = createSut()

        assertTrue(sut.start(0).isFailure)
        assertTrue(sut.state.value.hasStartFailed)

        val retry = launch { sut.start(0) }
        runCurrent()
        assertFalse(sut.state.value.hasStartFailed, "a retry still connecting reads as connecting")

        retryConnects.complete(Unit)
        retry.join()
        assertFalse(sut.state.value.hasStartFailed)
    }

    @Test
    fun `a start while already connected neither redoes the exit backup nor rewrites every activity`() = test {
        whenever(sparkService.isConnected).thenReturn(false, true)
        whenever(sparkService.connect(0)).thenReturn(true, false)
        whenever { sparkService.listPayments() }.thenReturn(listOf(sentPayment(fees = 2)))
        val sut = createSut()
        sut.start(0).getOrThrow()
        sut.start(0).getOrThrow()
        runCurrent()

        assertEquals(1L, sut.exitStateGeneration.value, "exit data backup signals after two starts")
        verify(activityRepo, times(1)).upsertActivity(any())
    }

    @Test
    fun `an invoice spark is still paying is reported pending`() = test {
        whenever(sparkService.isConnected).thenReturn(true)
        whenever { sparkService.listPayments() }
            .thenReturn(listOf(sentPayment(fees = 2).copy(status = PaymentStatus.PENDING)))

        val sut = createSut()
        sut.start(0).getOrThrow()

        val earlier = sut.earlierLightningSend("lnbc1280n1send", null)

        assertEquals(EarlierSend.Pending("hash"), earlier)
    }

    @Test
    fun `an unreadable history holds the node off an invoice spark started sending`() = test {
        cacheData.value = AppCacheData(sparkSendHashes = listOf("hash"))
        whenever(sparkService.isConnected).thenReturn(false)
        val sut = createSut()

        assertEquals(EarlierSend.Pending("hash"), sut.earlierLightningSend("lnbc1280n1send", "HASH"))

        whenever(sparkService.isConnected).thenReturn(true)
        whenever { sparkService.listPayments() }.thenAnswer { throw IllegalStateException("offline") }
        assertEquals(EarlierSend.Pending("hash"), sut.earlierLightningSend("lnbc1280n1send", "hash"))
    }

    @Test
    fun `an empty history spark has not synced yet holds the node off an invoice spark started sending`() = test {
        cacheData.value = AppCacheData(sparkSendHashes = listOf("hash"))
        whenever(sparkService.isConnected).thenReturn(true)
        whenever { sparkService.listPayments() }.thenReturn(emptyList())

        assertEquals(EarlierSend.Pending("hash"), createSut().earlierLightningSend("lnbc1280n1send", "hash"))
    }

    @Test
    fun `an unreadable history lets the node pay an invoice spark never sent`() = test {
        cacheData.value = AppCacheData(sparkSendHashes = listOf("other"))
        whenever(sparkService.isConnected).thenReturn(false)

        assertNull(createSut().earlierLightningSend("lnbc1280n1send", "hash"))
    }

    @Test
    fun `a restored wallet's unsynced spark refuses the node's pre-restore send while operators can't be asked`() =
        test {
            val restoredAt = now.epochSeconds
            cacheData.value = AppCacheData(sparkHistoryUnseededSince = restoredAt, sparkRestoredAt = restoredAt)
            whenever(sparkService.isConnected).thenReturn(true)
            val sut = createSut()

            assertFailsWith<SparkError.SendRefused> {
                sut.earlierLightningSend("lnbc1280n1send", "hash", invoiceCreatedAt = now.epochSeconds - 60)
            }
            assertFailsWith<SparkError.SendRefused> { sut.earlierLightningSend("lnbc1280n1send", "hash") }
        }

    @Test
    fun `a pre-restore invoice spark's list lacks is refused over the node while operators can't be asked`() = test {
        val restoredAt = now.epochSeconds - 60
        val cache = AppCacheData(sparkHistoryUnseededSince = restoredAt, sparkRestoredAt = restoredAt)
        val store = CacheStore(InMemoryDataStore(cache), clock)
        whenever(sparkService.isConnected).thenReturn(true)
        // Spark reports Synced while its payment-history sync failed, so its list lacks the pre-restore send.
        whenever { sparkService.listPayments() }.thenReturn(emptyList())
        val sut = createSut(store)
        sut.start(0).getOrThrow()
        val createdAt = restoredAt - 600

        assertFailsWith<SparkError.RestoredInvoiceUnverified> {
            sut.earlierLightningSend("lnbc1280n1send", "hash", createdAt, invoiceExpiresAt = now.epochSeconds + 600)
        }
        assertNull(store.data.first().sparkHistoryUnseededSince, "spark's own list still seeds the kept hashes")
        assertEquals(false, sut.hasWithdrawnTo("bcrt1qcontact"))
        assertTrue(sut.mayLackPayments(), "nor does it show what a pre-restore withdrawal paid")
        assertTrue(sut.mayLackPayments(madeAt = createdAt))
        assertFalse(sut.mayLackPayments(madeAt = now.epochSeconds))
        assertFailsWith<SparkError.RestoredInvoiceUnverified> {
            sut.earlierLightningSend("lnbc1280n1send", "hash", createdAt, invoiceExpiresAt = now.epochSeconds + 600)
        }
        assertNull(sut.earlierLightningSend("lnbc1280n1send", "hash", createdAt, invoiceExpiresAt = now.epochSeconds))
        assertNull(sut.earlierLightningSend("lnbc1280n1new", "new", now.epochSeconds, now.epochSeconds + 600))
    }

    @Test
    fun `a pre-restore invoice that outlasts a week is still refused on both rails on day 8`() = test {
        whenever(sparkService.getInfo()).thenReturn(info(10_000uL))
        val restoredAt = now.epochSeconds - 8 * 24 * 60 * 60L
        val store = CacheStore(InMemoryDataStore(AppCacheData(sparkRestoredAt = restoredAt)), clock)
        whenever(sparkService.isConnected).thenReturn(true)
        val createdAt = restoredAt - 600
        val expirySecs = 30 * 24 * 60 * 60L
        val prepared = prepared(feeSats = 0uL, createdAt = createdAt.toULong(), expirySecs = expirySecs.toULong())
        whenever { sparkService.prepareSend(any(), anyOrNull(), anyOrNull()) }.thenReturn(prepared)
        whenever { sparkService.send(any(), anyOrNull()) }.thenReturn(sentPayment(fees = 0))
        val sut = createSut(store)
        sut.start(0).getOrThrow()

        assertTrue(sut.holdsRestoredInvoices())
        assertFailsWith<SparkError.RestoredInvoiceUnverified> {
            sut.earlierLightningSend("lnbc1280n1send", "hash", createdAt, createdAt + expirySecs)
        }
        assertIs<SparkError.RestoredInvoiceUnverified>(sut.payInvoice("lnbc1280n1send", 128uL).exceptionOrNull())
        verify(sparkService, never()).send(any(), anyOrNull())
    }

    @Test
    fun `an invoice created after the restore pays over the node while spark is unsynced`() = test {
        cacheData.value = AppCacheData(sparkHistoryUnseededSince = now.epochSeconds, sparkRestoredAt = now.epochSeconds)
        whenever(sparkService.isConnected).thenReturn(false)

        assertNull(createSut().earlierLightningSend("lnbc1280n1send", "hash", invoiceCreatedAt = now.epochSeconds + 60))
    }

    @Test
    fun `an updated install that was never restored is never held while spark is unsynced`() = test {
        whenever(sparkService.isConnected).thenReturn(false)
        val sut = createSut()
        assertFalse(sut.mayLackPayments())

        assertNull(sut.earlierLightningSend("lnbc1280n1send", "hash", invoiceCreatedAt = 1L))
        assertNull(sut.earlierLightningSend("lnbc1280n1send", "hash"))
    }

    @Test
    fun `a clean optimization skip does not hold a notice or an exit`() = test {
        whenever(sparkService.isConnected).thenReturn(true)
        val sut = createSut()
        sut.start(0).getOrThrow()
        sparkEvents.emit(SdkEvent.AutoOptimization(AutoOptimizationEvent.Started(1u)))
        sparkEvents.emit(SdkEvent.AutoOptimization(AutoOptimizationEvent.Skipped))
        runCurrent()
        assertTrue(sut.hasOnlySettledSends())
        assertFalse(sut.needsSettling())
    }

    @Test
    fun `a completed swap or a skip after progress needs a sync after its last event`() = test {
        whenever(sparkService.isConnected).thenReturn(true)
        val sut = createSut()
        sut.start(0).getOrThrow()
        for (end in listOf(AutoOptimizationEvent.Completed, AutoOptimizationEvent.Skipped)) {
            sparkEvents.emit(SdkEvent.AutoOptimization(AutoOptimizationEvent.Started(1u)))
            sparkEvents.emit(SdkEvent.AutoOptimization(AutoOptimizationEvent.RoundCompleted(1u, 1u)))
            runCurrent()
            now += 2.seconds
            val boundary = now.epochSeconds.toULong()
            sparkEvents.emit(SdkEvent.AutoOptimization(end))
            runCurrent()
            assertFalse(sut.needsSettling())
            now += 1.seconds
            whenever { sparkService.getInfo() }.thenReturn(info(0uL).copy(lastSyncedAt = boundary))
            var resume: kotlinx.coroutines.flow.Flow<Boolean>? = null
            assertFalse(sut.hasOnlySettledSends { resume = it })
            val signal = checkNotNull(resume)
            sparkEvents.emit(SdkEvent.Synced)
            runCurrent()
            sut.refreshState().getOrThrow()
            assertNull(withTimeoutOrNull(1L) { signal.first() })
            whenever { sparkService.getInfo() }.thenReturn(info(0uL).copy(lastSyncedAt = boundary + 1uL))
            sut.refreshState().getOrThrow()
            assertEquals(true, withTimeoutOrNull(1L) { signal.first() })
            assertTrue(sut.hasOnlySettledSends())
        }
    }

    @Test
    fun `a skipped retry after a failed optimization keeps the original notice cutoff across restart`() = test {
        whenever(sparkService.isConnected).thenReturn(true)
        val sut = createSut()
        sut.start(0).getOrThrow()
        val boundary = (now + 330.seconds).epochSeconds.toULong()
        sparkEvents.emit(SdkEvent.AutoOptimization(AutoOptimizationEvent.Started(1u)))
        sparkEvents.emit(SdkEvent.AutoOptimization(AutoOptimizationEvent.Failed("offline")))
        runCurrent()
        now += 20.seconds
        repeat(2) { sparkEvents.emit(SdkEvent.AutoOptimization(AutoOptimizationEvent.Started(1u))) }
        sparkEvents.emit(SdkEvent.AutoOptimization(AutoOptimizationEvent.Skipped))
        runCurrent()
        assertFalse(sut.needsSettling())
        assertFalse(sut.hasOnlySettledSends())

        val restarted = createSut()
        restarted.start(0).getOrThrow()
        assertFalse(restarted.hasOnlySettledSends())
        now += 311.seconds
        val synced = info(0uL).copy(lastSyncedAt = boundary + 1uL)
        whenever { sparkService.getInfo() }.thenReturn(synced.copy(lastSyncError = SyncError.Network("offline")))
        assertFalse(restarted.hasOnlySettledSends())
        whenever { sparkService.getInfo() }.thenReturn(synced.copy(lastSyncedAt = boundary))
        assertFalse(restarted.hasOnlySettledSends())
        whenever { sparkService.getInfo() }.thenReturn(synced)
        assertTrue(restarted.hasOnlySettledSends())
    }

    @Test
    fun `a later skip or successful optimization cannot settle a cancelled swap for a notice`() = test {
        whenever(sparkService.isConnected).thenReturn(true)
        val sut = createSut()
        sut.start(0).getOrThrow()
        sparkEvents.emit(SdkEvent.AutoOptimization(AutoOptimizationEvent.Started(1u)))
        sparkEvents.emit(SdkEvent.AutoOptimization(AutoOptimizationEvent.Cancelled))
        sparkEvents.emit(SdkEvent.AutoOptimization(AutoOptimizationEvent.Skipped))
        runCurrent()
        assertFalse(sut.needsSettling())
        assertFalse(sut.hasOnlySettledSends())
        sparkEvents.emit(SdkEvent.AutoOptimization(AutoOptimizationEvent.Started(1u)))
        sparkEvents.emit(SdkEvent.AutoOptimization(AutoOptimizationEvent.Completed))
        runCurrent()
        sut.settleForExit().getOrThrow()
        assertFalse(sut.hasOnlySettledSends())
    }

    @Test
    fun `an optimization cut short by a reconnect holds notices only in that wallet until wipe`() = test {
        whenever(sparkService.isConnected).thenReturn(true)
        val store = CacheStore(InMemoryDataStore(AppCacheData()), clock)
        val sut = createSut(store)
        sut.start(0).getOrThrow()
        sparkEvents.emit(SdkEvent.AutoOptimization(AutoOptimizationEvent.Started(1u)))
        runCurrent()
        sut.setExiting(true).getOrThrow()
        sparkEvents.emit(SdkEvent.AutoOptimization(AutoOptimizationEvent.Skipped))
        runCurrent()
        assertFalse(sut.hasOnlySettledSends())
        val other = createSut(store)
        other.start(1).getOrThrow()
        assertTrue(other.hasOnlySettledSends())

        connectionRecovery.withIdentityChange {
            sut.wipe(0).getOrThrow()
            store.reset()
        }
        sut.start(0).getOrThrow()
        assertTrue(sut.hasOnlySettledSends())
    }

    @Test
    fun `a notice needs a successful sync begun after interrupted optimization grace and a current balance`() = test {
        whenever(sparkService.isConnected).thenReturn(true)
        val sut = createSut()
        sut.start(0).getOrThrow()
        val activity = now
        sparkEvents.emit(SdkEvent.AutoOptimization(AutoOptimizationEvent.Cancelled))
        runCurrent()
        now += 331.seconds
        val boundary = (activity + 330.seconds).epochSeconds.toULong()
        whenever { sparkService.getInfo() }.thenReturn(info(0uL).copy(lastSyncedAt = boundary))
        assertFalse(sut.hasOnlySettledSends())
        whenever { sparkService.getInfo() }.thenReturn(info(0uL).copy(lastSyncedAt = boundary + 1uL))
        assertTrue(sut.hasOnlySettledSends())
        whenever { sparkService.getInfo() }.thenReturn(info(100uL).copy(lastSyncedAt = boundary + 1uL))
        assertFalse(sut.hasOnlySettledSends())
    }

    @Test
    fun `a pending outgoing Spark payment without a lightning hash also prevents confirming a shortage`() = test {
        whenever(sparkService.isConnected).thenReturn(true)
        val sut = createSut()
        sut.start(0).getOrThrow()
        val sent = sentPayment(fees = 0).copy(details = null)
        whenever(sparkService.listPayments()).thenReturn(listOf(sent.copy(status = PaymentStatus.PENDING)))
        assertFalse(sut.hasOnlySettledSends())
        whenever(sparkService.listPayments()).thenReturn(listOf(sent))
        assertTrue(sut.hasOnlySettledSends())
        whenever(sparkService.isConnected).thenReturn(false)
        assertFalse(sut.hasOnlySettledSends())
    }

    @Test
    fun `spark's synced list seeds the restored hashes and a later unsynced start still refuses older invoices`() =
        test {
            val restoredAt = now.epochSeconds
            val restored = AppCacheData(sparkHistoryUnseededSince = restoredAt, sparkRestoredAt = restoredAt)
            val store = CacheStore(InMemoryDataStore(restored), clock)
            whenever(sparkService.isConnected).thenReturn(true)
            val failed = sentPayment(fees = 0).copy(id = "failed", status = PaymentStatus.FAILED).withHash("failed")
            whenever { sparkService.listPayments() }.thenReturn(listOf(sentPayment(fees = 2), failed))
            createSut(store).start(0).getOrThrow()

            assertEquals(listOf("hash"), store.data.first().sparkSendHashes)
            assertNull(store.data.first().sparkHistoryUnseededSince)

            whenever(sparkService.isConnected).thenReturn(false)
            val restarted = createSut(store)
            assertEquals(EarlierSend.Pending("hash"), restarted.earlierLightningSend("lnbc1280n1send", "hash"))
            assertFailsWith<SparkError.RestoredInvoiceUnverified> {
                restarted.earlierLightningSend("lnbc1280n1other", "other", invoiceCreatedAt = 1L)
            }
            assertNull(restarted.earlierLightningSend("lnbc1280n1other", "other", invoiceCreatedAt = now.epochSeconds))
        }

    @Test
    fun `a send spark's list seeded after a restore is not sent again by spark after an unsynced restart`() = test {
        val store = CacheStore(InMemoryDataStore(AppCacheData(sparkHistoryUnseededSince = now.epochSeconds)), clock)
        whenever(sparkService.isConnected).thenReturn(true)
        whenever { sparkService.listPayments() }.thenReturn(listOf(sentPayment(fees = 2)))
        whenever { sparkService.invoiceExpiresAt("lnbc1280n1send") }.thenReturn(now.epochSeconds.toULong() + 3_600uL)
        createSut(store).start(0).getOrThrow()
        assertEquals(listOf("hash"), store.data.first().sparkSendHashes)

        whenever { sparkService.getInfo() }.thenReturn(info(10_000uL).copy(lastSyncedAt = null))
        val prepared = prepared(feeSats = 0uL)
        whenever { sparkService.prepareSend(any(), anyOrNull(), anyOrNull()) }.thenReturn(prepared)
        whenever { sparkService.send(any(), anyOrNull()) }.thenReturn(sentPayment(fees = 0))
        val restarted = createSut(store)
        restarted.start(0).getOrThrow()

        val result = restarted.payInvoice("lnbc1280n1send", 128uL)

        // Spark's own list has it as paid, also before it syncs.
        assertEquals("hash", result.getOrThrow())
        verify(sparkService, never()).send(any(), anyOrNull())
    }

    @Test
    fun `an unsynced spark refuses a pre-restore invoice while operators can't be asked`() = test {
        val restored = AppCacheData(sparkHistoryUnseededSince = now.epochSeconds, sparkRestoredAt = now.epochSeconds)
        val store = CacheStore(InMemoryDataStore(restored), clock)
        whenever(sparkService.isConnected).thenReturn(true)
        whenever { sparkService.getInfo() }.thenReturn(info(10_000uL).copy(lastSyncedAt = null))
        val prepared = prepared(feeSats = 0uL, createdAt = (now.epochSeconds - 600).toULong(), expirySecs = 3_600uL)
        whenever { sparkService.prepareSend(any(), anyOrNull(), anyOrNull()) }.thenReturn(prepared)
        whenever { sparkService.send(any(), anyOrNull()) }.thenReturn(sentPayment(fees = 0))
        val sut = createSut(store)
        sut.start(0).getOrThrow()

        val result = sut.payInvoice("lnbc1280n1send", 128uL)

        assertIs<SparkError.RestoredInvoiceUnverified>(result.exceptionOrNull())
        verify(sparkService, never()).send(any(), anyOrNull())
    }

    @Test
    fun `an unsynced spark refuses a pre-restore invoice the operators show failed`() = test {
        whenever(sparkService.getInfo()).thenReturn(info(10_000uL))
        assertUnsyncedRestoredSend(operatorStatus = PaymentStatus.FAILED, isSent = false)
    }

    @Test
    fun `an unsynced spark sends a pre-restore invoice the operators show no send of`() = test {
        whenever(sparkService.getInfo()).thenReturn(info(10_000uL))
        assertUnsyncedRestoredSend(operatorStatus = null, isSent = true)
    }

    private suspend fun TestScope.assertUnsyncedRestoredSend(operatorStatus: PaymentStatus?, isSent: Boolean) {
        val restored = AppCacheData(sparkHistoryUnseededSince = now.epochSeconds, sparkRestoredAt = now.epochSeconds)
        val store = CacheStore(InMemoryDataStore(restored), clock)
        whenever(sparkService.isConnected).thenReturn(true)
        whenever { sparkService.getInfo() }.thenReturn(info(10_000uL).copy(lastSyncedAt = null))
        val prepared = prepared(feeSats = 0uL, createdAt = (now.epochSeconds - 600).toULong(), expirySecs = 3_600uL)
        whenever { sparkService.prepareSend(any(), anyOrNull(), anyOrNull()) }.thenReturn(prepared)
        whenever { sparkService.send(any(), anyOrNull()) }.thenReturn(sentPayment(fees = 0))
        sendStatus = { operatorStatus }
        val sut = createSut(store)
        sut.start(0).getOrThrow()

        val result = sut.payInvoice("lnbc1280n1send", 128uL)

        if (isSent) {
            assertTrue(result.isSuccess)
            verify(sparkService).send(any(), anyOrNull())
        } else {
            assertIs<SparkError.RestoredInvoiceUnverified>(result.exceptionOrNull())
            verify(sparkService, never()).send(any(), anyOrNull())
        }
    }

    @Test
    fun `a synced spark refuses a pre-restore invoice its list lacks while operators can't be asked`() = test {
        whenever(sparkService.getInfo()).thenReturn(info(10_000uL))
        val restoredAt = now.epochSeconds - 60
        val cache = AppCacheData(sparkHistoryUnseededSince = restoredAt, sparkRestoredAt = restoredAt)
        val store = CacheStore(InMemoryDataStore(cache), clock)
        whenever(sparkService.isConnected).thenReturn(true)
        // Spark reports Synced while its payment-history sync failed, so its list lacks the pre-restore send.
        val prepared = prepared(feeSats = 0uL, createdAt = (restoredAt - 600).toULong(), expirySecs = 3_600uL)
        whenever { sparkService.prepareSend(any(), anyOrNull(), anyOrNull()) }.thenReturn(prepared)
        whenever { sparkService.send(any(), anyOrNull()) }.thenReturn(sentPayment(fees = 0))
        val sut = createSut(store)
        sut.start(0).getOrThrow()
        assertNull(store.data.first().sparkHistoryUnseededSince)

        val result = sut.payInvoice("lnbc1280n1send", 128uL)

        assertIs<SparkError.RestoredInvoiceUnverified>(result.exceptionOrNull())
        verify(sparkService, never()).send(any(), anyOrNull())
    }

    @Test
    fun `a synced spark whose list and operators can't be read refuses a pre-restore invoice`() = test {
        whenever(sparkService.getInfo()).thenReturn(info(10_000uL))
        val restoredAt = now.epochSeconds - 60
        val cache = AppCacheData(sparkHistoryUnseededSince = restoredAt, sparkRestoredAt = restoredAt)
        val store = CacheStore(InMemoryDataStore(cache), clock)
        whenever(sparkService.isConnected).thenReturn(true)
        val prepared = prepared(feeSats = 0uL, createdAt = (restoredAt - 600).toULong(), expirySecs = 3_600uL)
        whenever { sparkService.prepareSend(any(), anyOrNull(), anyOrNull()) }.thenReturn(prepared)
        whenever { sparkService.send(any(), anyOrNull()) }.thenReturn(sentPayment(fees = 0))
        val sut = createSut(store)
        sut.start(0).getOrThrow()
        assertNull(store.data.first().sparkHistoryUnseededSince)
        whenever { sparkService.listPayments() }.thenThrow(RuntimeException("list failed"))

        val result = sut.payInvoice("lnbc1280n1send", 128uL)

        assertIs<SparkError.RestoredInvoiceUnverified>(result.exceptionOrNull())
        verify(sparkService, never()).send(any(), anyOrNull())
    }

    @Test
    fun `a synced spark sends an invoice created after the restore`() = test {
        whenever(sparkService.getInfo()).thenReturn(info(10_000uL))
        val restoredAt = now.epochSeconds - 60
        val cache = AppCacheData(sparkHistoryUnseededSince = restoredAt, sparkRestoredAt = restoredAt)
        val store = CacheStore(InMemoryDataStore(cache), clock)
        whenever(sparkService.isConnected).thenReturn(true)
        val prepared = prepared(feeSats = 0uL, createdAt = now.epochSeconds.toULong(), expirySecs = 3_600uL)
        whenever { sparkService.prepareSend(any(), anyOrNull(), anyOrNull()) }.thenReturn(prepared)
        whenever { sparkService.send(any(), anyOrNull()) }.thenReturn(sentPayment(fees = 0))
        val sut = createSut(store)
        sut.start(0).getOrThrow()

        sut.payInvoice("lnbc1280n1send", 128uL).getOrThrow()

        verify(sparkService).send(any(), anyOrNull())
    }

    @Test
    fun `a pre-restore invoice the operators show completed is refused on both rails`() = test {
        whenever(sparkService.getInfo()).thenReturn(info(10_000uL))
        assertRestoredInvoiceRefusedOnBothRails(status = PaymentStatus.COMPLETED)
    }

    @Test
    fun `a pre-restore invoice the operators show pending is refused on both rails`() = test {
        whenever(sparkService.getInfo()).thenReturn(info(10_000uL))
        assertRestoredInvoiceRefusedOnBothRails(status = PaymentStatus.PENDING)
    }

    @Test
    fun `a pre-restore invoice retries on both rails after its spark send failed`() = test {
        whenever(sparkService.getInfo()).thenReturn(info(10_000uL))
        val sut = restoredSparkForPreRestoreInvoice(status = null, stubStatus = true)
        val failed = sentPayment(fees = 0).copy(status = PaymentStatus.FAILED)
        whenever { sparkService.send(any(), anyOrNull()) }.thenReturn(failed, sentPayment(fees = 0))
        sut.payInvoice("lnbc1280n1send", 128uL)
        whenever { sparkService.listPayments() }.thenReturn(listOf(failed))
        // The operators show a send failed once every attempt at its hash was returned.
        sendStatus = { PaymentStatus.FAILED }
        val createdAt = now.epochSeconds - 660

        assertNull(sut.earlierLightningSend("lnbc1280n1send", "hash", createdAt, createdAt + 3_600))
        sut.payInvoice("lnbc1280n1send", 128uL).getOrThrow()
        verify(sparkService, times(2)).send(any(), anyOrNull())
    }

    @Test
    fun `a pre-restore invoice the operators show unsent pays on both rails when spark isn't preferred`() = test {
        whenever(sparkService.getInfo()).thenReturn(info(10_000uL))
        whenever(sparkService.prefersSpark).thenReturn(false)
        whenever(sparkService.carriesSparkAddress(any())).thenReturn(true)
        assertRestoredInvoicePaysOnBothRails()
    }

    @Test
    fun `a pre-restore invoice the operators show unsent pays on both rails when it carries no spark address`() =
        test {
            whenever(sparkService.getInfo()).thenReturn(info(10_000uL))
            whenever(sparkService.prefersSpark).thenReturn(true)
            whenever(sparkService.carriesSparkAddress(any())).thenReturn(false)
            assertRestoredInvoicePaysOnBothRails()
        }

    @Test
    fun `a spark-addressed pre-restore invoice the operators show unsent is refused while spark is preferred`() = test {
        whenever(sparkService.getInfo()).thenReturn(info(10_000uL))
        whenever(sparkService.prefersSpark).thenReturn(true)
        whenever(sparkService.carriesSparkAddress(any())).thenReturn(true)
        assertRestoredInvoiceRefusedOnBothRails(status = null)
    }

    @Test
    fun `a pre-restore invoice is refused on both rails when the operators can't be asked`() = test {
        whenever(sparkService.getInfo()).thenReturn(info(10_000uL))
        // setUp's status fetch fails, as when the operators are unreachable.
        assertRestoredInvoiceRefusedOnBothRails(status = null, stubStatus = false)
    }

    private suspend fun restoredSparkForPreRestoreInvoice(status: PaymentStatus?, stubStatus: Boolean): SparkRepo {
        val restoredAt = now.epochSeconds - 60
        val cache = AppCacheData(sparkHistoryUnseededSince = restoredAt, sparkRestoredAt = restoredAt)
        whenever(sparkService.isConnected).thenReturn(true)
        if (stubStatus) sendStatus = { status }
        val prepared = prepared(feeSats = 0uL, createdAt = (restoredAt - 600).toULong(), expirySecs = 3_600uL)
        whenever { sparkService.prepareSend(any(), anyOrNull(), anyOrNull()) }.thenReturn(prepared)
        whenever { sparkService.send(any(), anyOrNull()) }.thenReturn(sentPayment(fees = 0))
        return createSut(CacheStore(InMemoryDataStore(cache), clock)).also { it.start(0).getOrThrow() }
    }

    private suspend fun assertRestoredInvoiceRefusedOnBothRails(status: PaymentStatus?, stubStatus: Boolean = true) {
        val sut = restoredSparkForPreRestoreInvoice(status, stubStatus)
        val createdAt = now.epochSeconds - 660

        assertFailsWith<SparkError.RestoredInvoiceUnverified> {
            sut.earlierLightningSend("lnbc1280n1send", "hash", createdAt, createdAt + 3_600)
        }
        assertIs<SparkError.RestoredInvoiceUnverified>(sut.payInvoice("lnbc1280n1send", 128uL).exceptionOrNull())
        verify(sparkService, never()).send(any(), anyOrNull())
    }

    private suspend fun assertRestoredInvoicePaysOnBothRails() {
        val sut = restoredSparkForPreRestoreInvoice(status = null, stubStatus = true)
        val createdAt = now.epochSeconds - 660

        assertNull(sut.earlierLightningSend("lnbc1280n1send", "hash", createdAt, createdAt + 3_600))
        sut.payInvoice("lnbc1280n1send", 128uL).getOrThrow()
        verify(sparkService).send(any(), anyOrNull())
    }

    @Test
    fun `restored spark sends with valid invoices are kept, however many they are`() = test {
        val store = CacheStore(InMemoryDataStore(AppCacheData(sparkHistoryUnseededSince = now.epochSeconds)), clock)
        whenever(sparkService.isConnected).thenReturn(true)
        val sends = List(200) {
            sentPayment(fees = 2).copy(id = "send$it", timestamp = it.toULong()).withHash("paid$it")
        }
        whenever { sparkService.listPayments() }.thenReturn(sends)
        whenever { sparkService.invoiceExpiresAt(any()) }.thenReturn(now.epochSeconds.toULong() + 3_600uL)

        createSut(store).start(0).getOrThrow()

        assertEquals(List(200) { "paid$it" }, store.data.first().sparkSendHashes)
    }

    @Test
    fun `a kept spark send without an expiry gets its invoice's expiry when seeded`() = test {
        val cache = AppCacheData(sparkHistoryUnseededSince = now.epochSeconds, sparkSendHashes = listOf("paid0"))
        val store = CacheStore(InMemoryDataStore(cache), clock)
        whenever(sparkService.isConnected).thenReturn(true)
        val send = sentPayment(fees = 2).withHash("paid0")
        whenever { sparkService.listPayments() }.thenReturn(listOf(send))
        whenever { sparkService.invoiceExpiresAt(any()) }.thenReturn(now.epochSeconds.toULong() + 3_600uL)

        createSut(store).start(0).getOrThrow()

        assertEquals(mapOf("paid0" to now.epochSeconds + 3_600), store.data.first().sparkSendExpiries)
    }

    @Test
    fun `of several listed spark sends with one payment hash the latest expiry is kept`() = test {
        val expiries = listOf(60, 120, 3_600)
        for (expiry in expiries) {
            whenever { sparkService.invoiceExpiresAt("expires$expiry") }
                .thenReturn((now.epochSeconds + expiry).toULong())
        }
        whenever(sparkService.isConnected).thenReturn(true)
        // The latest one listed last and first.
        for (listed in listOf(expiries, expiries.reversed())) {
            val cache = AppCacheData(sparkHistoryUnseededSince = now.epochSeconds)
            val store = CacheStore(InMemoryDataStore(cache), clock)
            val sends = listed.mapIndexed { i, expiry ->
                sentPayment(fees = 2).copy(id = "send$i", timestamp = i.toULong())
                    .withHash(if (i == 1) "PAID0" else "paid0", invoice = "expires$expiry")
            }
            whenever { sparkService.listPayments() }.thenReturn(sends)

            createSut(store).start(0).getOrThrow()

            assertEquals(mapOf("paid0" to now.epochSeconds + 3_600), store.data.first().sparkSendExpiries)
        }
    }

    @Test
    fun `a list read before spark's first sync seeds no hashes`() = test {
        val store = CacheStore(InMemoryDataStore(AppCacheData(sparkHistoryUnseededSince = now.epochSeconds)), clock)
        whenever(sparkService.isConnected).thenReturn(true)
        whenever { sparkService.getInfo() }.thenReturn(info(0uL).copy(lastSyncedAt = null))
        createSut(store).start(0).getOrThrow()

        assertEquals(now.epochSeconds, store.data.first().sparkHistoryUnseededSince)
    }

    @Test
    fun `spark's synced event seeds the restored hashes`() = test {
        val store = CacheStore(InMemoryDataStore(AppCacheData(sparkHistoryUnseededSince = now.epochSeconds)), clock)
        whenever(sparkService.isConnected).thenReturn(true)
        whenever { sparkService.getInfo() }.thenReturn(info(0uL).copy(lastSyncedAt = null))
        val sut = createSut(store)
        sut.start(0).getOrThrow()
        assertEquals(now.epochSeconds, store.data.first().sparkHistoryUnseededSince)

        whenever { sparkService.getInfo() }.thenReturn(info(0uL))
        whenever { sparkService.listPayments() }.thenReturn(listOf(sentPayment(fees = 2)))
        sparkEvents.emit(SdkEvent.Synced)
        runCurrent()

        assertNull(store.data.first().sparkHistoryUnseededSince)
        assertEquals(listOf("hash"), store.data.first().sparkSendHashes)
    }

    @Test
    fun `a spark retry recorded while an older list is read holds the node off the invoice`() = test {
        whenever(sparkService.getInfo()).thenReturn(info(10_000uL))
        whenever(sparkService.isConnected).thenReturn(true)
        val failed = sentPayment(fees = 0).copy(status = PaymentStatus.FAILED)
        whenever { sparkService.listPayments() }.thenReturn(listOf(failed))
        val prepared = prepared(feeSats = 0uL)
        whenever { sparkService.prepareSend(any(), anyOrNull(), anyOrNull()) }.thenReturn(prepared)
        whenever { sparkService.send(any(), anyOrNull()) }
            .thenReturn(sentPayment(fees = 0).copy(status = PaymentStatus.PENDING))
        val sut = createSut()
        sut.start(0).getOrThrow()
        var isRetried = false
        // Spark retries the invoice the node is about to pay, and its send returns, while this list is read.
        whenever { sparkService.listPayments() }.doSuspendableAnswer {
            if (!isRetried) {
                isRetried = true
                sut.payInvoice("lnbc1280n1send", 128uL)
            }
            listOf(failed)
        }

        assertEquals(EarlierSend.Pending("hash"), sut.earlierLightningSend("lnbc1280n1send", "hash"))
    }

    @Test
    fun `a spark retry paused before its journal writes reads as in flight over an older failed row`() = test {
        whenever(sparkService.getInfo()).thenReturn(info(10_000uL))
        whenever(sparkService.isConnected).thenReturn(true)
        whenever { sparkService.listPayments() }
            .thenReturn(listOf(sentPayment(fees = 0).copy(status = PaymentStatus.FAILED)))
        val prepared = prepared(feeSats = 0uL)
        whenever { sparkService.prepareSend(any(), anyOrNull(), anyOrNull()) }.thenReturn(prepared)
        whenever { sparkService.send(any(), anyOrNull()) }.thenReturn(sentPayment(fees = 0))
        val journaling = CompletableDeferred<Unit>()
        whenever { cacheStore.addSparkSendHash(any(), anyOrNull()) }.doSuspendableAnswer { journaling.await() }
        val sut = createSut()
        sut.start(0).getOrThrow()
        val mark = sut.sendRecordMark()

        val retry = async { sut.payInvoice("lnbc1280n1send", 128uL) }
        runCurrent()

        // Recorded, but its journal is not written yet, so Spark's list still reads the older attempt's failure.
        assertTrue(sut.hasRecordedSendSince(mark, "hash"))
        assertEquals(PaymentStatus.FAILED, assertIs<SparkLightningSend.Found>(sut.lightningSend("hash")).status)
        assertTrue(sut.isSendInFlight("hash"), "a paused retry read as settled")
        journaling.complete(Unit)
        assertEquals("hash", retry.await().getOrThrow())
        assertFalse(sut.isSendInFlight("hash"))
    }

    @Test
    fun `a readable history without a live attempt lets the node pay a recorded invoice`() = test {
        cacheData.value = AppCacheData(sparkSendHashes = listOf("hash"))
        whenever(sparkService.isConnected).thenReturn(true)
        whenever { sparkService.listPayments() }
            .thenReturn(listOf(sentPayment(fees = 0).copy(status = PaymentStatus.FAILED)))
        val sut = createSut()
        sut.start(0).getOrThrow()

        assertNull(sut.earlierLightningSend("lnbc1280n1send", "hash"))
    }

    @Test
    fun `a kept spark send is open while spark doesn't answer, unless spark told that it isn't`() = test {
        cacheData.value = AppCacheData(
            sparkSendHashes = listOf("hash"),
            sparkUncertainSends = mapOf("uncertain" to now.epochSeconds),
        )
        val restarted = createSut()
        assertTrue(restarted.isKeptSendOpen("HASH"), "Started")
        assertTrue(restarted.isKeptSendOpen("uncertain"), "Uncertain")
        assertFalse(restarted.isKeptSendOpen("other"), "Not kept")
        assertFalse(restarted.mayHaveSend("other"), "Not kept")
        cacheData.value = AppCacheData(sparkHistoryUnseededSince = now.epochSeconds)
        assertTrue(restarted.mayHaveSend("other"), "Restored, so the kept ones can lack some")
        whenever(cacheStore.data).thenReturn(flow { throw IOException("locked") })
        assertTrue(restarted.isKeptSendOpen("other"), "Not readable")
        whenever(cacheStore.data).thenReturn(cacheData)

        cacheData.value = AppCacheData(sparkSendHashes = listOf("hash", "unlisted"))
        whenever(sparkService.isConnected).thenReturn(true)
        var listed: List<Payment>? = emptyList()
        whenever { sparkService.listPayments() }.doSuspendableAnswer { listed ?: awaitCancellation() }
        val sut = createSut()
        sut.start(0).getOrThrow()
        for (hash in listOf("hash", "unlisted")) {
            listed = null
            withTimeoutOrNull(1.seconds) { sut.earlierLightningSend("lnbc-$hash", hash) }
            assertTrue(sut.isKeptSendOpen(hash), "No answer: $hash")

            listed = listOf(sentPayment(fees = 0).copy(status = PaymentStatus.FAILED))
            assertNull(sut.earlierLightningSend("lnbc-$hash", hash))
            assertFalse(sut.isKeptSendOpen(hash), "Answered: $hash")

            listed = null
            withTimeoutOrNull(1.seconds) { sut.earlierLightningSend("lnbc-$hash", hash) }
            assertTrue(sut.isKeptSendOpen(hash), "No answer again: $hash")
        }
    }

    @Test
    fun `a spark send is recorded before it goes out`() = test {
        whenever(sparkService.getInfo()).thenReturn(info(10_000uL))
        whenever(sparkService.isConnected).thenReturn(true)
        val prepared = prepared(feeSats = 0uL)
        whenever { sparkService.prepareSend(any(), anyOrNull(), anyOrNull()) }.thenReturn(prepared)
        whenever { sparkService.listPayments() }.thenReturn(emptyList())
        whenever { sparkService.send(any(), anyOrNull()) }.thenReturn(sentPayment(fees = 0))

        createSut().payInvoice("lnbc1280n1send", 128uL).getOrThrow()

        inOrder(cacheStore, sparkService) {
            verifyBlocking(cacheStore) { addSparkSendHash(eq("hash"), anyOrNull()) }
            verifyBlocking(sparkService) { send(any(), anyOrNull()) }
        }
    }

    @Test
    fun `a send spark failed is not held from the node while spark is disconnected`() = test {
        cacheData.value = AppCacheData(sparkSendHashes = listOf("hash"))
        whenever { cacheStore.removeSparkSendHash(any()) }.thenAnswer { call ->
            cacheData.update { it.copy(sparkSendHashes = it.sparkSendHashes - call.getArgument<String>(0)) }
        }
        whenever(sparkService.isConnected).thenReturn(true)
        val sut = createSut()
        sut.start(0).getOrThrow()

        sparkEvents.emit(SdkEvent.PaymentFailed(sentPayment(fees = 0).copy(status = PaymentStatus.FAILED)))
        whenever(sparkService.isConnected).thenReturn(false)

        assertNull(sut.earlierLightningSend("lnbc1280n1send", "hash"))
    }

    @Test
    fun `a send that failed while the app was closed is released when spark syncs on start`() = test {
        cacheData.value = AppCacheData(sparkSendHashes = listOf("hash"))
        whenever { cacheStore.removeSparkSendHash(any()) }.thenAnswer { call ->
            cacheData.update { it.copy(sparkSendHashes = it.sparkSendHashes - call.getArgument<String>(0)) }
        }
        whenever(sparkService.isConnected).thenReturn(true)
        whenever { sparkService.listPayments() }
            .thenReturn(listOf(sentPayment(fees = 0).copy(status = PaymentStatus.FAILED)))
        val sut = createSut()

        sut.start(0).getOrThrow()
        whenever(sparkService.isConnected).thenReturn(false)

        assertNull(sut.earlierLightningSend("lnbc1280n1send", "hash"))
    }

    @Test
    fun `a spark send with no row holds the node after a restart until its invoice expires`() = test {
        cacheData.value = AppCacheData(
            sparkSendHashes = listOf("hash", "expired"),
            sparkSendExpiries = mapOf("hash" to now.epochSeconds + 3_600, "expired" to now.epochSeconds - 1),
        )
        whenever(sparkService.isConnected).thenReturn(true)
        val sut = createSut()

        sut.start(0).getOrThrow()

        assertEquals(
            EarlierSend.Pending("hash"),
            sut.earlierLightningSend("lnbc1280n1send", "hash"),
            "The node may pay an invoice whose Spark send a later sync can still resume",
        )
        assertEquals(SparkSendStatus(PaymentStatus.PENDING), sut.lightningSendStatuses()?.get("hash"))
        assertEquals(setOf("hash"), sut.attemptedLightningPaymentHashes())
        assertNull(sut.earlierLightningSend("lnbc1280n1expired", "expired"))
    }

    @Test
    fun `a paid send whose invoice is unexpired still holds the node while spark cant list`() = test {
        val store = CacheStore(InMemoryDataStore(AppCacheData()), clock)
        store.addSparkSendHash("hash", expiresAt = now.epochSeconds + 3_600)
        val newer = List(200) { sentPayment(fees = 2).copy(id = "send$it").withHash("newer$it") }
        repeat(200) { store.addSparkSendHash("newer$it", expiresAt = now.epochSeconds - 1) }
        whenever(sparkService.isConnected).thenReturn(true)
        whenever { sparkService.listPayments() }.thenReturn(listOf(sentPayment(fees = 2)) + newer)
        val sut = createSut(store)
        sut.start(0).getOrThrow()
        whenever { sparkService.listPayments() }.thenThrow(IllegalStateException("list failed"))
        val message = "The node may pay an unexpired invoice Spark already paid"
        assertEquals(EarlierSend.Paid("hash"), sut.earlierLightningSend("lnbc1280n1other", "hash"), message)

        // After a restart only its kept hash tells of it.
        val restarted = createSut(store)
        assertEquals(EarlierSend.Pending("hash"), restarted.earlierLightningSend("lnbc1280n1other", "hash"), message)
    }

    @Test
    fun `a payment spark made after the node failed stays open in QuickPay past its invoice's expiry`() = test {
        val record = QuickPayLedgerRecord(
            id = "record",
            amountCents = 100,
            dayKey = "2027-01-01",
            invoicePaymentHash = "hash",
            phase = QuickPayRecordPhase.SUBMITTED,
        )
        val ledger = QuickPayLedger(version = 1, dayKey = "2027-01-01", spentCents = 100, records = listOf(record))
        val store = CacheStore(InMemoryDataStore(AppCacheData(quickPayLedger = ledger)), clock)
        store.addSparkSendHash("hash", expiresAt = now.epochSeconds - 1)
        whenever(sparkService.isConnected).thenReturn(true)
        whenever { sparkService.listPayments() }.thenReturn(listOf(sentPayment(fees = 2)))
        val sut = createSut(store)
        sut.start(0).getOrThrow()
        assertEquals(
            SparkSendStatus(PaymentStatus.COMPLETED, feePaidMsat = 2_000uL),
            sut.lightningSendStatuses()?.get("hash"),
        )

        // Restarted, so that only what is kept tells of it while Spark can't list its payments.
        whenever { sparkService.listPayments() }.thenThrow(IllegalStateException("list failed"))
        val node = mock<LightningRepo> {
            on { uncertainNodeSends() } doReturn emptySet()
            on { listPaymentsOrNull() } doReturn listOf(failedNodeSend("hash"))
        }
        val listing = RepoModule.provideQuickPayPaymentLookup(node, createSut(store)).listing(setOf("hash"))

        assertEquals(QuickPayReconcileRow.Status.FAILED, listing.rows.single().status)
        assertEquals(setOf("hash"), listing.unread)
    }

    private fun failedNodeSend(hash: String) = NodePaymentDetails(
        id = hash,
        kind = PaymentKind.Bolt11(hash = hash, preimage = null, secret = null, description = null, bolt11 = hash),
        amountMsat = 128_000uL,
        feePaidMsat = null,
        direction = PaymentDirection.OUTBOUND,
        status = NodePaymentStatus.FAILED,
        latestUpdateTimestamp = 0uL,
    )

    @Test
    fun `an uncertain send is pending while spark can't list`() = test {
        cacheData.value = AppCacheData(sparkUncertainSends = mapOf("uncertain" to now.epochSeconds))
        whenever(sparkService.isConnected).thenReturn(true)
        whenever { sparkService.listPayments() }.thenReturn(emptyList())
        val sut = createSut()
        sut.start(0).getOrThrow()
        whenever { sparkService.listPayments() }.thenThrow(IllegalStateException("list failed"))

        assertEquals(EarlierSend.Pending("uncertain"), sut.earlierLightningSend("lnbc1280n1send", "uncertain"))
        assertNull(sut.earlierLightningSend("lnbc1280n1other", "other"))
    }

    @Test
    fun `spark's paid and failed sends are trimmed when spark syncs on start`() = test {
        whenever(sparkService.isConnected).thenReturn(true)
        whenever { sparkService.listPayments() }.thenReturn(
            listOf(
                sentPayment(fees = 0),
                sentPayment(fees = 0).copy(id = "failed", status = PaymentStatus.FAILED).withHash("FAILED"),
                sentPayment(fees = 0).copy(id = "pending", status = PaymentStatus.PENDING).withHash("PENDING"),
                sentPayment(fees = 0).copy(id = "retry", status = PaymentStatus.FAILED).withHash("PENDING"),
            )
        )
        val sut = createSut()

        sut.start(0).getOrThrow()

        verifyBlocking(cacheStore) {
            trimSparkSendHashes(
                paid = setOf("hash"),
                failed = setOf("failed"),
                listed = setOf("hash", "failed", "pending"),
                live = setOf("pending"),
            )
        }
    }

    @Test
    fun `a retry that starts and returns while the activity sync runs keeps its hash`() = test {
        whenever(sparkService.getInfo()).thenReturn(info(10_000uL))
        val store = CacheStore(InMemoryDataStore(AppCacheData(sparkSendHashes = listOf("hash"))), clock)
        whenever(sparkService.isConnected).thenReturn(true)
        val failed = sentPayment(fees = 0).copy(status = PaymentStatus.FAILED)
        val retry = sentPayment(fees = 0).copy(id = "retry", status = PaymentStatus.PENDING)
        whenever { sparkService.listPayments() }.thenReturn(listOf(failed), listOf(failed, retry))
        val recording = CompletableDeferred<Unit>()
        whenever { activityRepo.getActivity(any(), any()) }.doSuspendableAnswer {
            recording.await()
            Result.success(null)
        }
        val prepared = prepared(feeSats = 0uL)
        whenever { sparkService.prepareSend(any(), anyOrNull(), anyOrNull()) }.thenReturn(prepared)
        whenever { sparkService.send(any(), anyOrNull()) }.thenReturn(retry)
        val sut = createSut(store)
        val starting = async { sut.start(0) }
        runCurrent()
        // The listing read before the activity loop shows the invoice failed; its retry starts and returns meanwhile.
        val paying = async { sut.payInvoice("lnbc1280n1send", 128uL) }
        runCurrent()
        recording.complete(Unit)
        starting.await().getOrThrow()
        paying.await()

        assertTrue("hash" in store.data.first().sparkSendHashes, "A stale listing dropped a live retry's hash")
    }

    @Test
    fun `a retry in flight when the activity sync reads spark's list keeps its hash after it ends`() = test {
        whenever(sparkService.getInfo()).thenReturn(info(10_000uL))
        val store = CacheStore(InMemoryDataStore(AppCacheData(sparkSendHashes = listOf("hash"))), clock)
        whenever(sparkService.isConnected).thenReturn(true)
        val failed = sentPayment(fees = 0).copy(status = PaymentStatus.FAILED)
        val retry = sentPayment(fees = 0).copy(id = "retry", status = PaymentStatus.PENDING)
        val prepared = prepared(feeSats = 0uL)
        whenever { sparkService.prepareSend(any(), anyOrNull(), anyOrNull()) }.thenReturn(prepared)
        val sending = CompletableDeferred<Unit>()
        whenever { sparkService.send(any(), anyOrNull()) }.doSuspendableAnswer {
            sending.await()
            retry
        }
        var paying: Deferred<Result<String>>? = null
        var lists = 0
        // The retry recorded before this list ends while the list, which still shows it failed, is read.
        whenever { sparkService.listPayments() }.doSuspendableAnswer {
            // The refresh reads the list first, then the activity sync.
            val list = paying?.let { ++lists } ?: 0
            if (list == 2) {
                sending.complete(Unit)
                paying?.await()
            }
            if (list <= 2) listOf(failed) else listOf(failed, retry)
        }
        val sut = createSut(store)
        paying = backgroundScope.async { sut.payInvoice("lnbc1280n1send", 128uL) }
        runCurrent()

        sut.start(0).getOrThrow()

        assertTrue("hash" in store.data.first().sparkSendHashes, "A stale listing dropped a retry that ended")
    }

    @Test
    fun `a retry in flight when the release reads spark's list again keeps its hash after it ends`() = test {
        whenever(sparkService.getInfo()).thenReturn(info(10_000uL))
        cacheData.value = AppCacheData(sparkSendHashes = listOf("hash"))
        whenever { cacheStore.removeSparkSendHash(any()) }.thenAnswer { call ->
            cacheData.update { it.copy(sparkSendHashes = it.sparkSendHashes - call.getArgument<String>(0)) }
        }
        whenever(sparkService.isConnected).thenReturn(true)
        val failed = sentPayment(fees = 0).copy(status = PaymentStatus.FAILED)
        val prepared = prepared(feeSats = 0uL)
        whenever { sparkService.prepareSend(any(), anyOrNull(), anyOrNull()) }.thenReturn(prepared)
        val sending = CompletableDeferred<Unit>()
        whenever { sparkService.send(any(), anyOrNull()) }.doSuspendableAnswer {
            sending.await()
            sentPayment(fees = 0).copy(status = PaymentStatus.PENDING)
        }
        var paying: Deferred<Result<String>>? = null
        var lists = 0
        // The retry ends while the release's second read, which still shows it failed, is read.
        whenever { sparkService.listPayments() }.doSuspendableAnswer {
            // The refresh and the activity sync read the list first, then the release reads it again.
            if (paying != null && ++lists == 3) {
                sending.complete(Unit)
                paying?.await()
            }
            listOf(failed)
        }
        val sut = createSut()
        paying = backgroundScope.async { sut.payInvoice("lnbc1280n1send", 128uL) }
        runCurrent()

        sut.start(0).getOrThrow()

        assertTrue("hash" in cacheData.value.sparkSendHashes, "The release dropped a retry that ended while it read")
    }

    @Test
    fun `a claimed deposit hides only its own output of the transaction`() = test {
        whenever(sparkService.isConnected).thenReturn(true)
        whenever { sparkService.listUnclaimedDeposits() }.thenReturn(
            listOf(0u, 1u).map { DepositInfo("txid", it, 50_000uL, false, null, null, null, null, null, null) }
        )
        whenever { sparkService.listPayments() }.thenReturn(listOf(depositPayment()))
        val sut = createSut()

        sut.refreshState().getOrThrow()

        assertEquals(50_000uL, sut.state.value.pendingDepositSats, "another output of the claimed tx was hidden")
    }

    @Test
    fun `a failed send does not release a hash its retry still holds pending`() = test {
        cacheData.value = AppCacheData(sparkSendHashes = listOf("hash"))
        whenever { cacheStore.removeSparkSendHash(any()) }.thenAnswer { call ->
            cacheData.update { it.copy(sparkSendHashes = it.sparkSendHashes - call.getArgument<String>(0)) }
        }
        whenever(sparkService.isConnected).thenReturn(true)
        val failed = sentPayment(fees = 0).copy(id = "first", status = PaymentStatus.FAILED)
        val retry = sentPayment(fees = 0).copy(id = "retry", status = PaymentStatus.PENDING)
        whenever { sparkService.listPayments() }.thenReturn(listOf(failed, retry))
        val sut = createSut()

        sut.start(0).getOrThrow()
        sparkEvents.emit(SdkEvent.PaymentFailed(failed))
        whenever(sparkService.isConnected).thenReturn(false)

        assertEquals(EarlierSend.Pending("hash"), sut.earlierLightningSend("lnbc1280n1send", "hash"))
    }

    @Test
    fun `a retry spark is still sending keeps its hash held through the activity sync`() = test {
        whenever(sparkService.getInfo()).thenReturn(info(10_000uL))
        cacheData.value = AppCacheData(sparkSendHashes = listOf("hash"))
        whenever { cacheStore.removeSparkSendHash(any()) }.thenAnswer { call ->
            cacheData.update { it.copy(sparkSendHashes = it.sparkSendHashes - call.getArgument<String>(0)) }
        }
        whenever(sparkService.isConnected).thenReturn(true)
        val failed = sentPayment(fees = 0).copy(status = PaymentStatus.FAILED)
        whenever { sparkService.listPayments() }.thenReturn(listOf(failed))
        val prepared = prepared(feeSats = 0uL)
        whenever { sparkService.prepareSend(any(), anyOrNull(), anyOrNull()) }.thenReturn(prepared)
        val sending = CompletableDeferred<Unit>()
        whenever { sparkService.send(any(), anyOrNull()) }.doSuspendableAnswer {
            sending.await()
            sentPayment(fees = 0).copy(status = PaymentStatus.PENDING)
        }
        val sut = createSut()
        backgroundScope.launch { sut.payInvoice("lnbc1280n1send", 128uL) }
        runCurrent()

        sut.start(0).getOrThrow()

        assertTrue("hash" in cacheData.value.sparkSendHashes)
        sending.complete(Unit)
    }

    @Test
    fun `an uncertain send spark never recorded is no longer held from the node`() = test {
        cacheData.value = AppCacheData(sparkSendHashes = listOf("hash"))
        whenever { cacheStore.removeSparkSendHash(any()) }.thenAnswer { call ->
            cacheData.update { it.copy(sparkSendHashes = it.sparkSendHashes - call.getArgument<String>(0)) }
        }
        whenever(sparkService.isConnected).thenReturn(true)
        val prepared = prepared(feeSats = 0uL)
        whenever { sparkService.prepareSend(any(), anyOrNull(), anyOrNull()) }.thenReturn(prepared)
        whenever { sparkService.send(any(), anyOrNull()) }.thenAnswer { throw IllegalStateException("lost") }
        // Spark's resync reaches it after the send failed, so a send it doesn't list never went out.
        whenever { sparkService.getInfo() }.thenReturn(
            info(10_000uL).copy(lastSyncedAt = now.epochSeconds.toULong() + 1uL)
        )
        val sut = createSut()

        assertIs<PaymentPendingException>(sut.payInvoice("lnbc1280n1send", 128uL).exceptionOrNull())
        advanceTimeBy(15_000)
        runCurrent()
        whenever(sparkService.isConnected).thenReturn(false)

        assertNull(sut.earlierLightningSend("lnbc1280n1send", "hash"))
    }

    @Test
    fun `replaying a send keeps the payment note stored on its activity`() = test {
        whenever { activityRepo.getActivity(eq("hash"), any()) }
            .thenReturn(Result.success(Activity.Lightning(storedSend(PaymentState.SUCCEEDED, message = "for coffee"))))
        whenever { sparkService.listPayments() }.thenReturn(listOf(sentPayment(fees = 2)))
        whenever(sparkService.isConnected).thenReturn(true)

        createSut().start(0).getOrThrow()

        val activity = argumentCaptor<Activity>()
        verify(activityRepo).upsertActivity(activity.capture())
        assertEquals("for coffee", (activity.firstValue as Activity.Lightning).v1.message)
    }

    @Test
    fun `a send recorded after its comment was saved shows the comment`() = test {
        savePendingComment("thanks")
        whenever(sparkService.isConnected).thenReturn(true)
        createSut().start(0).getOrThrow()

        sparkEvents.emit(SdkEvent.PaymentSucceeded(sentPayment(fees = 2)))

        assertEquals(listOf("thanks"), recordedMessages())
        assertTrue(cacheData.value.pendingLightningMessages.isEmpty(), "The comment on the activity is still pending")
    }

    @Test
    fun `a comment set on the activity while its send is recorded stays`() = test {
        savePendingComment("thanks")
        whenever { activityRepo.getActivity(eq("hash"), any()) }.doSuspendableAnswer {
            // Send sets the comment right after this read, which still has the activity without it.
            cacheData.update { it.copy(pendingLightningMessages = emptyMap()) }
            Result.success(Activity.Lightning(storedSend(PaymentState.PENDING)))
        }
        whenever(sparkService.isConnected).thenReturn(true)
        createSut().start(0).getOrThrow()

        sparkEvents.emit(SdkEvent.PaymentSucceeded(sentPayment(fees = 2)))

        assertEquals(listOf("thanks"), recordedMessages())
    }

    @Test
    fun `a pending comment leaves the note a send's activity has`() = test {
        savePendingComment("thanks")
        whenever { activityRepo.getActivity(eq("hash"), any()) }
            .thenReturn(Result.success(Activity.Lightning(storedSend(PaymentState.PENDING, message = "for coffee"))))
        whenever(sparkService.isConnected).thenReturn(true)
        createSut().start(0).getOrThrow()

        sparkEvents.emit(SdkEvent.PaymentSucceeded(sentPayment(fees = 2)))

        assertEquals(listOf("for coffee"), recordedMessages())
    }

    @Test
    fun `a comment takes the place of the description hash that a failed try over a channel left`() = test {
        savePendingComment("thanks")
        whenever { activityRepo.getActivity(eq("hash"), any()) }
            .thenReturn(Result.success(Activity.Lightning(storedSend(PaymentState.FAILED, message = "a".repeat(64)))))
        whenever(sparkService.isConnected).thenReturn(true)
        createSut().start(0).getOrThrow()

        sparkEvents.emit(SdkEvent.PaymentSucceeded(sentPayment(fees = 2)))

        assertEquals(listOf("thanks"), recordedMessages())
        assertTrue(cacheData.value.pendingLightningMessages.isEmpty(), "The comment on the activity is still pending")
    }

    @Test
    fun `a comment stays pending until its send's activity is saved`() = test {
        savePendingComment("thanks")
        whenever { activityRepo.upsertActivity(any()) }
            .thenReturn(
                Result.failure(IllegalStateException("write failed")),
                Result.failure(IllegalStateException("write failed")),
                Result.success(Unit),
            )
        whenever(sparkService.isConnected).thenReturn(true)
        createSut().start(0).getOrThrow()

        sparkEvents.emit(SdkEvent.PaymentSucceeded(sentPayment(fees = 2)))
        assertEquals(listOf("thanks", "thanks"), recordedMessages(), "The writes that fail, at the event and after it")
        assertEquals(mapOf("hash" to "thanks"), cacheData.value.pendingLightningMessages)
        whenever { sparkService.listPayments() }.thenReturn(listOf(sentPayment(fees = 2)))
        sparkEvents.emit(SdkEvent.Synced)

        assertEquals(listOf("thanks", "thanks", "thanks"), recordedMessages(), "The write is tried again")
        assertTrue(cacheData.value.pendingLightningMessages.isEmpty(), "The comment on the activity is still pending")
    }

    private fun savePendingComment(comment: String) {
        cacheData.value = AppCacheData(pendingLightningMessages = mapOf("hash" to comment))
        whenever { cacheStore.removePendingLightningMessage(any()) }.thenAnswer { call ->
            cacheData.update {
                it.copy(pendingLightningMessages = it.pendingLightningMessages - call.getArgument<String>(0))
            }
        }
    }

    private suspend fun recordedMessages(): List<String> {
        val activities = argumentCaptor<Activity>()
        verify(activityRepo, atLeastOnce()).upsertActivity(activities.capture())
        return activities.allValues.map { (it as Activity.Lightning).v1.message }
    }

    @Test
    fun `a spark-paid swap hold shows the delivered amount, the swap fee and the payment's note`() = test {
        cacheData.value = AppCacheData(paykitSwapHolds = mapOf("hash" to PaykitSwapHold(deliveredSats = 100uL, "Swap")))
        val hold = sentPayment(fees = 2).let {
            it.copy(details = (it.details as PaymentDetails.Lightning).copy(description = "pubky-swap reverse id"))
        }
        whenever { activityRepo.getActivity(eq("hash"), any()) }.thenReturn(Result.success(null))
        whenever { sparkService.listPayments() }.thenReturn(listOf(hold))
        whenever(sparkService.isConnected).thenReturn(true)

        createSut().start(0).getOrThrow()

        val activity = argumentCaptor<Activity>()
        verify(activityRepo).upsertActivity(activity.capture())
        val row = (activity.firstValue as Activity.Lightning).v1
        assertEquals(100uL, row.value)
        assertEquals(30uL, row.fee)
        assertEquals("Swap", row.message)
    }

    @Test
    fun `replaying a failed spark attempt never downgrades a payment that succeeded`() = test {
        whenever { activityRepo.getActivity(eq("hash"), any()) }
            .thenReturn(Result.success(Activity.Lightning(storedSend(PaymentState.SUCCEEDED))))
        whenever { sparkService.listPayments() }
            .thenReturn(listOf(sentPayment(fees = 0).copy(status = PaymentStatus.FAILED)))
        whenever(sparkService.isConnected).thenReturn(true)

        createSut().start(0).getOrThrow()

        verify(activityRepo, never()).upsertActivity(any())
    }

    private fun storedSend(status: PaymentState, message: String = "") = LightningActivity.create(
        id = "hash",
        txType = ActivityPaymentType.SENT,
        status = status,
        value = 128uL,
        invoice = "lnbc1280n1send",
        timestamp = 1uL,
        message = message,
    )

    @Test
    fun `records a send's fee once a sync reports it`() = test {
        whenever(sparkService.isConnected).thenReturn(true)
        val sut = createSut()
        sut.start(0).getOrThrow()

        sparkEvents.emit(SdkEvent.PaymentSucceeded(sentPayment(fees = 0)))
        whenever { sparkService.listPayments() }.thenReturn(listOf(sentPayment(fees = 2)))
        sparkEvents.emit(SdkEvent.Synced)

        val activities = argumentCaptor<Activity>()
        verify(activityRepo, times(2)).upsertActivity(activities.capture())
        assertEquals(listOf(0uL, 2uL), activities.allValues.map { (it as Activity.Lightning).v1.fee })
    }

    @Test
    fun `a start whose activity write failed syncs the activities again`() = test {
        whenever(sparkService.isConnected).thenReturn(false, true)
        whenever(sparkService.connect(0)).thenReturn(true, false)
        whenever { sparkService.listPayments() }.thenReturn(listOf(receivedPayment()))
        var saved = 0
        whenever { activityRepo.upsertActivity(any()) }
            .thenReturn(Result.failure(IllegalStateException("write failed")))
            .thenAnswer { Result.success(Unit).also { saved++ } }
        val sut = createSut()

        sut.start(0)
        sut.start(0)

        assertTrue(saved > 0, "The receive whose write failed was never saved")
    }

    @Test
    fun `a receive that failed to save is written again at the next sync`() = test {
        whenever(sparkService.isConnected).thenReturn(true)
        val sut = createSut()
        sut.start(0).getOrThrow()
        whenever { activityRepo.upsertActivity(any()) }
            .thenReturn(Result.failure(IllegalStateException("write failed")), Result.success(Unit))

        sparkEvents.emit(SdkEvent.PaymentSucceeded(receivedPayment()))
        whenever { sparkService.listPayments() }.thenReturn(listOf(receivedPayment()))
        sparkEvents.emit(SdkEvent.Synced)
        sparkEvents.emit(SdkEvent.Synced)

        verify(activityRepo, times(2)).upsertActivity(any())
    }

    @Test
    fun `a failed activity read keeps its stored note contact and seen time and retries at the next sync`() = test {
        whenever(sparkService.isConnected).thenReturn(true)
        val sut = createSut()
        sut.start(0).getOrThrow()
        val stored = LightningActivity.create(
            id = "hash",
            txType = ActivityPaymentType.SENT,
            status = PaymentState.PENDING,
            value = 128uL,
            invoice = "lnbc1280n1send",
            timestamp = 1uL,
            message = "note",
            contact = "contact",
            seenAt = 5uL,
        )
        whenever { activityRepo.getActivity(eq("hash"), any()) }
            .thenReturn(
                Result.failure(IllegalStateException("read failed")),
                Result.success(Activity.Lightning(stored)),
            )

        sparkEvents.emit(SdkEvent.PaymentSucceeded(sentPayment(fees = 2)))
        whenever { sparkService.listPayments() }.thenReturn(listOf(sentPayment(fees = 2)))
        sparkEvents.emit(SdkEvent.Synced)

        val activities = argumentCaptor<Activity>()
        verify(activityRepo, times(1)).upsertActivity(activities.capture())
        val written = (activities.firstValue as Activity.Lightning).v1
        assertEquals("note", written.message)
        assertEquals("contact", written.contact)
        assertEquals(5uL, written.seenAt)
    }

    @Test
    fun `an activity the user deleted is not written again`() = test {
        whenever(sparkService.isConnected).thenReturn(true)
        val sut = createSut()
        sut.start(0).getOrThrow()
        whenever { activityRepo.upsertActivity(any()) }.thenReturn(Result.failure(ActivityDeletedError("hash")))

        sparkEvents.emit(SdkEvent.PaymentSucceeded(receivedPayment()))
        whenever { sparkService.listPayments() }.thenReturn(listOf(receivedPayment()))
        sparkEvents.emit(SdkEvent.Synced)

        verify(activityRepo, times(1)).upsertActivity(any())
    }

    @Test
    fun `marks a withdrawal's arrival as a transfer by the txid its send returned`() = test {
        val arrival = OnchainActivity.create(
            id = "arrival",
            txType = ActivityPaymentType.RECEIVED,
            txId = "withdrawal",
            value = 4_917uL,
            fee = 0uL,
            address = "bc1q",
            timestamp = 1uL,
        )
        whenever { activityRepo.getOnchainActivityByTxId(eq("withdrawal"), any()) }.thenReturn(arrival)
        whenever { activityRepo.updateActivity(any(), any(), any()) }.thenReturn(Result.success(Unit))
        whenever(sparkService.isConnected).thenReturn(true)
        whenever { sparkService.getInfo() }.thenReturn(info(10_000uL))
        whenever { sparkService.prepareSend(any(), anyOrNull(), anyOrNull()) }
            .thenReturn(withdrawal(expiresAt = now.epochSeconds.toULong() + 600uL))
        val sent = sentPayment(fees = 1_470).copy(
            method = PaymentMethod.WITHDRAW,
            details = PaymentDetails.Withdraw("withdrawal", 0u, ADDRESS),
        )
        whenever { sparkService.send(any(), anyOrNull()) }.thenReturn(sent)
        val sut = createSut()

        assertFalse(sut.markWithdrawalAsTransfer("withdrawal"))
        sut.withdrawAll(ADDRESS, confirmedFeeSats = 500uL).getOrThrow()

        assertTrue(sut.markWithdrawalAsTransfer("withdrawal"))
        assertFalse(sut.markWithdrawalAsTransfer("other"))
        val updated = argumentCaptor<Activity>()
        verify(activityRepo).updateActivity(eq("arrival"), updated.capture(), any())
        assertTrue((updated.firstValue as Activity.Onchain).v1.isTransfer)
    }

    @Test
    fun `lists a withdrawal with its fee and marks its arrival in Savings as a transfer`() = test {
        val arrival = OnchainActivity.create(
            id = "arrival",
            txType = ActivityPaymentType.RECEIVED,
            txId = "withdrawal",
            value = 4_917uL,
            fee = 0uL,
            address = "bc1q",
            timestamp = 1uL,
        )
        whenever { activityRepo.getOnchainActivityByTxId(eq("withdrawal"), any()) }.thenReturn(arrival)
        whenever { activityRepo.updateActivity(any(), any(), any()) }.thenReturn(Result.success(Unit))
        val withdrawal = sentPayment(fees = 1_470).copy(
            method = PaymentMethod.WITHDRAW,
            details = PaymentDetails.Withdraw("withdrawal", 0u, ADDRESS),
        )
        whenever { sparkService.listPayments() }.thenReturn(listOf(withdrawal))
        whenever(sparkService.isConnected).thenReturn(true)

        val sut = createSut()
        sut.start(0).getOrThrow()

        val updated = argumentCaptor<Activity>()
        verify(activityRepo).updateActivity(eq("arrival"), updated.capture(), any())
        assertTrue((updated.firstValue as Activity.Onchain).v1.isTransfer)
        assertEquals(listOf(SparkWithdrawal("withdrawal", 128uL, 1_470uL)), sut.state.value.withdrawals)
    }

    @Test
    fun `keeps the exit data backup from before an exit while it runs`() = test {
        whenever(sparkService.isConnected).thenReturn(true)
        whenever { sparkService.exportExitState() }.thenReturn("state")
        val sut = createSut()
        sut.start(0).getOrThrow()
        assertEquals("state", sut.exitBackup().getOrThrow()?.exitState)

        SparkExitStore(File(Env.sparkExitRecordPath(0))).save(SparkExitFixtures.record())

        assertNull(sut.exitBackup().getOrThrow())
    }

    @Test
    fun `offers no withdrawal to a Paykit contact during an emergency exit`() = test {
        val sut = readySpark(balanceSats = 50_000uL)
        assertTrue(sut.canWithdraw(20_500uL))
        val prepared = sparkService.prepareSend(contactEndpoint.value, 20_000uL)
        // It starts while the withdrawal is quoted.
        whenever { sparkService.prepareSend(eq(contactEndpoint.value), eq(20_000uL), anyOrNull()) }.thenAnswer {
            sut.holdForExit()
            prepared
        }

        assertNull(sut.withdrawalRouteLeg(contactEndpoint, 20_000uL).getOrThrow())
        assertFalse(sut.canWithdraw(1uL))
        clearInvocations(sparkService)
        assertNull(sut.withdrawalRouteLeg(contactEndpoint, 20_000uL).getOrThrow())
        verify(sparkService, never()).prepareSend(any(), anyOrNull(), anyOrNull())
    }

    @Test
    fun `quotes a withdrawal to a Paykit contact as a route leg`() = test {
        val sut = readySpark(balanceSats = 50_000uL)

        val leg = sut.withdrawalRouteLeg(contactEndpoint, 20_000uL).getOrThrow()

        assertEquals(
            ServiceRouteLeg(
                service = "spark",
                endpoint = contactEndpoint,
                delivered = paykitSats(20_000uL),
                debit = paykitSats(20_500uL),
                atomicity = "trusted",
                validUntilUnix = 1_900_000_000uL,
            ),
            leg,
        )
    }

    @Test
    fun `offers no route leg the balance cannot cover with its fee`() = test {
        val sut = readySpark(balanceSats = 20_499uL)

        assertIs<SparkError.WithdrawalOverBalance>(sut.withdrawalRouteLeg(contactEndpoint, 20_000uL).exceptionOrNull())
    }

    @Test
    fun `quotes no route leg while an earlier contact withdrawal settles`() = test {
        val sut = readySpark(balanceSats = 50_000uL)
        cacheData.update {
            it.copy(pendingSparkWithdrawal = PendingSparkWithdrawal("bcrt1qearlier", 5_000uL, "earlier-contact"))
        }

        assertIs<SparkError.WithdrawalPending>(sut.withdrawalRouteLeg(contactEndpoint, 20_000uL).exceptionOrNull())
        verify(sparkService, never()).prepareSend(any(), anyOrNull(), anyOrNull())
    }

    @Test
    fun `an earlier withdrawal settles for its address and its contact only`() = test {
        val sut = readySpark(balanceSats = 50_000uL)
        assertFalse(sut.isWithdrawalSettling("bcrt1qearlier", "earlier-contact"))

        cacheData.update {
            it.copy(pendingSparkWithdrawal = PendingSparkWithdrawal("bcrt1qearlier", 5_000uL, "earlier-contact"))
        }

        assertTrue(sut.isWithdrawalSettling("bcrt1qearlier", "other-contact"))
        assertTrue(sut.isWithdrawalSettling("bcrt1qother", "earlier-contact"))
        assertFalse(sut.isWithdrawalSettling("bcrt1qother", "other-contact"))
        assertFalse(sut.isWithdrawalSettling("bcrt1qother", null))
    }

    @Test
    fun `quotes a route leg whose debit takes the whole balance`() = test {
        val sut = readySpark(balanceSats = 20_500uL)

        assertEquals(20_500uL, sut.withdrawalRouteLeg(contactEndpoint, 20_000uL).getOrThrow()?.debitSat)
    }

    @Test
    fun `tells a spark withdrawal from a transaction ldk holds`() = test {
        whenever { sparkService.listPayments() }.thenReturn(listOf(contactWithdrawal()))
        val sut = readySpark(balanceSats = 50_000uL)

        assertTrue(sut.isWithdrawal("withdrawal", isSent = true))
        assertFalse(sut.isWithdrawal("ldk-send", isSent = true))
    }

    @Test
    fun `the savings receipt of a spark withdrawal stays boostable`() = test {
        whenever { sparkService.listPayments() }.thenReturn(listOf(contactWithdrawal()))
        val sut = readySpark(balanceSats = 50_000uL)

        assertFalse(sut.isWithdrawal("withdrawal", isSent = false), "Savings owns the output the withdrawal pays")
    }

    @Test
    fun `records a withdrawal to a contact with its contact and fee`() = test {
        val sut = journaledSpark()
        whenever { sparkService.send(any(), anyOrNull()) }.thenReturn(contactWithdrawal())

        assertEquals("withdrawal", sut.withdraw("bcrt1qcontact", 20_000uL, "pubkycontact").getOrThrow())

        val activity = argumentCaptor<Activity>()
        verify(activityRepo).upsertActivity(activity.capture())
        val onchain = assertIs<Activity.Onchain>(activity.firstValue).v1
        assertEquals(ActivityPaymentType.SENT, onchain.txType)
        assertEquals(20_000uL, onchain.value)
        assertEquals(300uL, onchain.fee)
        assertEquals("pubkycontact", onchain.contact)
        assertNull(cacheData.value.pendingSparkWithdrawal)
    }

    @Test
    fun `a completed contact withdrawal stays unconfirmed until its payout is mined`() = test {
        val sut = journaledSpark()
        whenever { sparkService.send(any(), anyOrNull()) }.thenReturn(contactWithdrawal())

        sut.withdraw("bcrt1qcontact", 20_000uL, "pubkycontact").getOrThrow()

        val activity = argumentCaptor<Activity>()
        verify(activityRepo).upsertActivity(activity.capture())
        assertFalse(
            assertIs<Activity.Onchain>(activity.firstValue).v1.confirmed,
            "Spark completes a withdrawal once its provider takes the payout on, before the payout is mined",
        )
    }

    @Test
    fun `a contact withdrawal is confirmed once the chain lists its payout in a block`() = test {
        val sent = sentContactActivity(confirmed = false)
        whenever { sparkService.listPayments() }.thenReturn(listOf(contactWithdrawal()))
        whenever { activityRepo.getActivity(eq("withdrawal"), any()) }.thenReturn(Result.success(sent))
        whenever { onchainService.unspentOutputs(eq("bcrt1qcontact"), any(), anyOrNull()) }
            .thenReturn(listOf(payoutOutput(txid = "withdrawal", confirmations = 1u)))

        readySpark(balanceSats = 50_000uL)
        advanceUntilIdle()

        val activities = argumentCaptor<Activity>()
        verify(activityRepo, atLeastOnce()).upsertActivity(activities.capture())
        assertTrue(activities.allValues.any { assertIs<Activity.Onchain>(it).v1.confirmed })
    }

    @Test
    fun `a contact withdrawal whose payout is still in the mempool stays unconfirmed`() = test {
        whenever { sparkService.listPayments() }.thenReturn(listOf(contactWithdrawal()))
        whenever { activityRepo.getActivity(eq("withdrawal"), any()) }
            .thenReturn(Result.success(sentContactActivity(confirmed = false)))
        whenever { onchainService.unspentOutputs(eq("bcrt1qcontact"), any(), anyOrNull()) }
            .thenReturn(listOf(payoutOutput(txid = "withdrawal", confirmations = 0u)))

        readySpark(balanceSats = 50_000uL)
        advanceUntilIdle()

        val activities = argumentCaptor<Activity>()
        verify(activityRepo, atLeastOnce()).upsertActivity(activities.capture())
        assertTrue(activities.allValues.none { assertIs<Activity.Onchain>(it).v1.confirmed })
    }

    @Test
    fun `a contact withdrawal is confirmed from its transaction once the contact spent the payout`() = test {
        whenever { sparkService.listPayments() }.thenReturn(listOf(contactWithdrawal()))
        whenever { activityRepo.getActivity(eq("withdrawal"), any()) }
            .thenReturn(Result.success(sentContactActivity(confirmed = false)))
        whenever { onchainService.unspentOutputs(eq("bcrt1qcontact"), any(), anyOrNull()) }.thenReturn(emptyList())
        whenever { payoutChain.isMined("withdrawal") }.thenReturn(true)

        readySpark(balanceSats = 50_000uL)
        advanceUntilIdle()

        val activities = argumentCaptor<Activity>()
        verify(activityRepo, atLeastOnce()).upsertActivity(activities.capture())
        assertTrue(
            activities.allValues.any { assertIs<Activity.Onchain>(it).v1.confirmed },
            "A payout spent before Bitkit saw it mined no longer lists as unspent, so its transaction is asked",
        )
    }

    @Test
    fun `a payout listed unspent in the mempool is not asked about by its transaction`() = test {
        whenever { sparkService.listPayments() }.thenReturn(listOf(contactWithdrawal()))
        whenever { activityRepo.getActivity(eq("withdrawal"), any()) }
            .thenReturn(Result.success(sentContactActivity(confirmed = false)))
        whenever { onchainService.unspentOutputs(eq("bcrt1qcontact"), any(), anyOrNull()) }
            .thenReturn(listOf(payoutOutput(txid = "withdrawal", confirmations = 0u)))

        readySpark(balanceSats = 50_000uL)
        advanceUntilIdle()

        verify(payoutChain, never()).isMined(any())
    }

    @Test
    fun `a confirmed contact withdrawal is not looked up on chain again`() = test {
        whenever { sparkService.listPayments() }.thenReturn(listOf(contactWithdrawal()))
        whenever { activityRepo.getActivity(eq("withdrawal"), any()) }
            .thenReturn(Result.success(sentContactActivity(confirmed = true)))

        readySpark(balanceSats = 50_000uL)
        advanceUntilIdle()

        verify(onchainService, never()).unspentOutputs(any(), any(), anyOrNull())
        verify(payoutChain, never()).isMined(any())
    }

    @Test
    fun `a contact withdrawal is confirmed from its transaction when electrum fails`() = test {
        whenever { sparkService.listPayments() }.thenReturn(listOf(contactWithdrawal()))
        whenever { activityRepo.getActivity(eq("withdrawal"), any()) }
            .thenReturn(Result.success(sentContactActivity(confirmed = false)))
        whenever { onchainService.unspentOutputs(eq("bcrt1qcontact"), any(), anyOrNull()) }
            .thenAnswer { throw IllegalStateException("electrum down") }
        whenever { payoutChain.isMined("withdrawal") }.thenReturn(true)

        readySpark(balanceSats = 50_000uL)
        advanceUntilIdle()

        val activities = argumentCaptor<Activity>()
        verify(activityRepo, atLeastOnce()).upsertActivity(activities.capture())
        assertTrue(
            activities.allValues.any { assertIs<Activity.Onchain>(it).v1.confirmed },
            "An Electrum failure should fall back to the Esplora lookup of the payout transaction",
        )
    }

    @Test
    fun `confirming a mined payout keeps a seen time written during the chain lookup`() = test {
        val unseen = sentContactActivity(confirmed = false)
        val seen = Activity.Onchain(unseen.v1.copy(seenAt = 42uL))
        whenever { sparkService.listPayments() }.thenReturn(listOf(contactWithdrawal()))
        var stored: Activity = unseen
        // A Result answer is unboxed, so the stub answers with the activity itself.
        whenever { activityRepo.getActivity(eq("withdrawal"), any()) }.thenAnswer { stored }
        whenever { onchainService.unspentOutputs(eq("bcrt1qcontact"), any(), anyOrNull()) }.thenAnswer {
            // The user opens the activity list while the Electrum lookup is in flight.
            stored = seen
            listOf(payoutOutput(txid = "withdrawal", confirmations = 1u))
        }

        readySpark(balanceSats = 50_000uL)
        advanceUntilIdle()

        val activities = argumentCaptor<Activity>()
        verify(activityRepo, atLeastOnce()).upsertActivity(activities.capture())
        val confirmed = activities.allValues.map { assertIs<Activity.Onchain>(it).v1 }.single { it.confirmed }
        assertEquals(42uL, confirmed.seenAt, "The confirm upsert reverted a seen time written during its lookup")
    }

    private fun sentContactActivity(confirmed: Boolean) = Activity.Onchain(
        OnchainActivity.create(
            id = "withdrawal",
            txType = ActivityPaymentType.SENT,
            txId = "withdrawal",
            value = 20_000uL,
            fee = 300uL,
            address = "bcrt1qcontact",
            timestamp = 1uL,
            confirmed = confirmed,
            contact = "pubkycontact",
        )
    )

    private fun payoutOutput(txid: String, confirmations: UInt) = AccountUtxo(
        txid = txid,
        vout = 0u,
        amount = 20_000uL,
        blockHeight = if (confirmations > 0u) 100u else 0u,
        address = "bcrt1qcontact",
        path = "",
        confirmations = confirmations,
        coinbase = false,
        own = false,
        required = null,
    )

    @Test
    fun `an accepted withdrawal stays sent after a restart whose list lacks it`() = test {
        journaledSpark().also { whenever { sparkService.send(any(), anyOrNull()) }.thenReturn(contactWithdrawal()) }
            .withdraw("bcrt1qcontact", 20_000uL, "pubkycontact").getOrThrow()
        assertNull(cacheData.value.pendingSparkWithdrawal)
        // After a restart before the request's proof completed, Spark's list lacks the withdrawal.
        whenever { sparkService.listPayments() }.thenReturn(emptyList())
        val restarted = createSut()

        whenever { sparkService.getInfo() }
            .thenReturn(info(50_000uL).copy(lastSyncError = SyncError.Network("operators unreachable")))
        restarted.start(0).getOrThrow()
        assertEquals(
            SparkWithdrawalOutcome.Sent("withdrawal"),
            restarted.withdrawalOutcome("bcrt1qcontact", 20_000uL, emptySet()),
            "A failed sync after the restart must not release a request Spark accepted",
        )

        whenever { sparkService.getInfo() }.thenReturn(info(50_000uL))
        restarted.start(0).getOrThrow()
        assertEquals(
            SparkWithdrawalOutcome.Sent("withdrawal"),
            restarted.withdrawalOutcome("bcrt1qcontact", 20_000uL, emptySet()),
            "A list that lacks an accepted withdrawal is no proof it never sent",
        )
        assertNotEquals(
            SparkWithdrawalOutcome.Sent("withdrawal"),
            restarted.withdrawalOutcome("bcrt1qcontact", 20_000uL, setOf("withdrawal")),
            "An earlier attempt's withdrawal never settles a new one",
        )
    }

    @Test
    fun `a cached withdrawal never settles a retry after a restart whose list lacks it`() = test {
        journaledSpark().also { whenever { sparkService.send(any(), anyOrNull()) }.thenReturn(contactWithdrawal()) }
            .withdraw("bcrt1qcontact", 20_000uL, "pubkycontact").getOrThrow()
        whenever { sparkService.listPayments() }.thenReturn(emptyList())
        val restarted = createSut().also { it.start(0).getOrThrow() }

        val earlierTxids = restarted.withdrawalTxidsTo("bcrt1qcontact")

        assertNotEquals(
            SparkWithdrawalOutcome.Sent("withdrawal"),
            restarted.withdrawalOutcome("bcrt1qcontact", 20_000uL, earlierTxids),
        )
    }

    @Test
    fun `an address counts as withdrawn to unless the withdrawal failed`() = test {
        val sut = journaledSpark()
        whenever { sparkService.listPayments() }.thenReturn(emptyList())
        assertEquals(false, sut.hasWithdrawnTo("bcrt1qcontact"))

        whenever { sparkService.listPayments() }.thenReturn(listOf(contactWithdrawal()))
        assertEquals(true, sut.hasWithdrawnTo("bcrt1qcontact"))
        assertEquals(false, sut.hasWithdrawnTo("bcrt1qother"))

        whenever { sparkService.listPayments() }
            .thenReturn(listOf(contactWithdrawal().copy(status = PaymentStatus.FAILED)))
        cacheData.update {
            it.copy(sentSparkWithdrawals = listOf(SentSparkWithdrawal("bcrt1qcontact", 20_000uL, "withdrawal")))
        }
        assertEquals(false, sut.hasWithdrawnTo("bcrt1qcontact"))

        cacheData.update { it.copy(pendingSparkWithdrawal = PendingSparkWithdrawal("bcrt1qcontact", 20_000uL, null)) }
        assertEquals(true, sut.hasWithdrawnTo("bcrt1qcontact"))
    }

    @Test
    fun `withdrawals can't be told while spark is out only until a restored wallet read its list`() = test {
        val sut = journaledSpark()
        whenever(sparkService.isConnected).thenReturn(false)
        assertEquals(false, sut.hasWithdrawnTo("bcrt1qcontact"))

        cacheData.update {
            it.copy(sentSparkWithdrawals = listOf(SentSparkWithdrawal("bcrt1qcontact", 20_000uL, "withdrawal")))
        }
        assertEquals(true, sut.hasWithdrawnTo("bcrt1qcontact"))

        cacheData.update { AppCacheData(sparkHistoryUnseededSince = 1L) }
        assertNull(sut.hasWithdrawnTo("bcrt1qcontact"))
    }

    @Test
    fun `a withdrawal from before a restore stays known once spark is out`() = test {
        val store = restoredCacheStore()
        whenever { sparkService.listPayments() }.thenReturn(
            listOf(contactWithdrawal(), withdrawalTo("bcrt1qfailed", PaymentStatus.FAILED))
        )
        readySpark(balanceSats = 50_000uL, cacheStore = store)
        assertNull(store.data.first().sparkHistoryUnseededSince)

        val restarted = restartedWithoutSpark(store)

        assertEquals(true, restarted.hasWithdrawnTo("bcrt1qcontact"))
        assertEquals(false, restarted.hasWithdrawnTo("bcrt1qfailed"))
    }

    @Test
    fun `a withdrawal pending after a restore counts as sent only once spark completed it`() = test {
        val store = restoredCacheStore()
        whenever { sparkService.listPayments() }
            .thenReturn(listOf(contactWithdrawal().copy(status = PaymentStatus.PENDING)))
        readySpark(balanceSats = 50_000uL, cacheStore = store)

        val restarted = restartedWithoutSpark(store)

        assertEquals(true, restarted.hasWithdrawnTo("bcrt1qcontact"))
        assertEquals(
            SparkWithdrawalOutcome.Unknown,
            restarted.withdrawalOutcome("bcrt1qcontact", 20_000uL, emptySet()),
        )

        whenever { sparkService.listPayments() }.thenReturn(listOf(contactWithdrawal()))
        readySpark(balanceSats = 50_000uL, cacheStore = store)

        assertEquals(
            SparkWithdrawalOutcome.Sent("withdrawal"),
            restartedWithoutSpark(store).withdrawalOutcome("bcrt1qcontact", 20_000uL, emptySet()),
        )
    }

    @Test
    fun `a withdrawal that was pending after a restore and failed no longer counts`() = test {
        val store = restoredCacheStore()
        whenever { sparkService.listPayments() }
            .thenReturn(listOf(contactWithdrawal().copy(status = PaymentStatus.PENDING)))
        readySpark(balanceSats = 50_000uL, cacheStore = store)

        val failed = contactWithdrawal().copy(status = PaymentStatus.FAILED)
        whenever { sparkService.listPayments() }.thenReturn(listOf(failed))
        sparkEvents.emit(SdkEvent.PaymentFailed(failed))
        runCurrent()

        assertEquals(false, restartedWithoutSpark(store).hasWithdrawnTo("bcrt1qcontact"))
    }

    @Test
    fun `the oldest of many withdrawals stays known`() = test {
        val earlier = (1..20).map { SentSparkWithdrawal("bcrt1qearlier$it", 20_000uL, "earlier$it") }
        val store = CacheStore(InMemoryDataStore(AppCacheData(sentSparkWithdrawals = earlier)), clock)
        whenever { sparkService.send(any(), anyOrNull()) }.thenReturn(contactWithdrawal())

        readySpark(balanceSats = 50_000uL, cacheStore = store)
            .withdraw("bcrt1qcontact", 20_000uL, "pubkycontact").getOrThrow()
        whenever { sparkService.listPayments() }.thenReturn(listOf(contactWithdrawal()))
        sparkEvents.emit(SdkEvent.Synced)
        runCurrent()

        val restarted = restartedWithoutSpark(store)
        assertEquals(true, restarted.hasWithdrawnTo("bcrt1qearlier1"))
        assertEquals(true, restarted.hasWithdrawnTo("bcrt1qcontact"))
        assertEquals(21, store.data.first().sentSparkWithdrawals.size, "each withdrawal is kept once")
    }

    @Test
    fun `a list a wipe overtook leaves no withdrawal in the next wallet's cache`() = test {
        val store = CacheStore(InMemoryDataStore(AppCacheData()), clock)
        readySpark(balanceSats = 50_000uL, cacheStore = store)
        val list = pausedList()
        sparkEvents.emit(SdkEvent.NewDeposits(emptyList()))
        runCurrent()

        connectionRecovery.withIdentityChange { store.reset() }
        list.complete(listOf(contactWithdrawal()))
        runCurrent()

        assertEquals(emptyList(), store.data.first().sentSparkWithdrawals)
        assertEquals(false, restartedWithoutSpark(store).hasWithdrawnTo("bcrt1qcontact"))
    }

    @Test
    fun `a list a wipe overtook leaves the next restored wallet waiting for its own`() = test {
        val store = restoredCacheStore()
        readySpark(balanceSats = 50_000uL, cacheStore = store)
        store.update { it.copy(sparkHistoryUnseededSince = now.epochSeconds) }
        val list = pausedList()
        sparkEvents.emit(SdkEvent.Synced)
        runCurrent()

        connectionRecovery.withIdentityChange { store.reset() }
        store.update { it.copy(sparkHistoryUnseededSince = now.epochSeconds) }
        list.complete(listOf(contactWithdrawal(), sentPayment(fees = 0)))
        runCurrent()

        val cache = store.data.first()
        assertEquals(emptyList(), cache.sentSparkWithdrawals)
        assertEquals(emptyList(), cache.sparkSendHashes)
        assertNull(restartedWithoutSpark(store).hasWithdrawnTo("bcrt1qcontact"), "Its own list wasn't read yet")
    }

    @Test
    fun `a read that a wipe overtook shows nothing of the wiped wallet`() = test {
        val sut = readySpark(balanceSats = 50_000uL)
        val read = CompletableDeferred<Unit>()
        var isWiped = false
        doSuspendableAnswer {
            check(!isWiped) { "Spark is disconnected" }
            read.await()
            info(50_000uL)
        }.whenever(sparkService).getInfo()
        whenever { sparkService.listPayments() }.thenReturn(listOf(depositPayment()))
        val refresh = launch { sut.refreshState() }
        sparkEvents.emit(SdkEvent.Synced)
        runCurrent()

        connectionRecovery.withIdentityChange { sut.wipe(0).getOrThrow() }
        isWiped = true
        val wiped = sut.state.value
        assertEquals(0uL, wiped.balanceSats)
        read.complete(Unit)
        refresh.join()
        runCurrent()

        assertEquals(wiped, sut.state.value)
    }

    @Test
    fun `payments that are recorded late stop at a wipe`() = test {
        whenever(sparkService.isConnected).thenReturn(true)
        whenever { sparkService.getInfo() }.thenReturn(info(900uL))
        val payments = listOf("first", "second").map { sentPayment(fees = 1).withHash(it).copy(id = it) }
        whenever { sparkService.listPayments() }.thenReturn(payments)
        whenever { activityRepo.getActivity(any(), any()) }.thenReturn(Result.failure(AppError("locked")))
        val sut = createSut()
        sut.start(0).getOrThrow()
        val recording = CompletableDeferred<Unit>()
        val recorded = mutableListOf<String>()
        whenever { activityRepo.getActivity(any(), any()) }.doSuspendableAnswer {
            recorded += it.getArgument<String>(0)
            recording.await()
            Result.success(null)
        }
        val refresh = launch { sut.refreshState() }
        runCurrent()

        connectionRecovery.withIdentityChange { sut.wipe(0).getOrThrow() }
        recording.complete(Unit)
        refresh.join()

        assertEquals(listOf("first"), recorded)
    }

    @Test
    fun `a payment event that a wipe overtook isn't recorded or told in the next wallet`() = test {
        whenever(sparkService.isConnected).thenReturn(true)
        val sut = createSut()
        sut.start(0).getOrThrow()
        val told = mutableListOf<Event>()
        backgroundScope.launch { sut.nodeEvents.collect { told += it } }
        val received = SdkEvent.PaymentSucceeded(receivedPayment())
        val sent = SdkEvent.PaymentSucceeded(sentPayment(fees = 0))
        val failed = SdkEvent.PaymentFailed(sentPayment(fees = 0).copy(status = PaymentStatus.FAILED))
        val withdrawn = SdkEvent.PaymentSucceeded(contactWithdrawal())
        val paidInUsdt = SdkEvent.PaymentMetadataUpdated(UsdtSpendingFixtures.payment())
        cacheData.update { it.copy(pendingSparkWithdrawal = PendingSparkWithdrawal("bcrt1qcontact", 20_000uL, null)) }
        // Where the wipe overtakes the event, and how many writes of its activity had begun then.
        val cases = listOf(
            Triple(received, "the refresh", 0),
            Triple(failed, "the list after the refresh", 0),
            Triple(sent, "the read of its hold", 0),
            Triple(received, "the read of its row", 0),
            Triple(received, "a read after its row's", 0),
            Triple(withdrawn, "a read after its row's", 0),
            Triple(paidInUsdt, "the read of its row", 0),
            Triple(received, "the write", 1),
            Triple(failed, "the write", 1),
            Triple(sent, "the write", 1),
        )
        for ((event, wipedAt, begun) in cases) {
            val gate = CompletableDeferred<Unit>()
            val lists = ArrayDeque(listOf("the refresh", "the list after the refresh"))
            var writes = 0
            doSuspendableAnswer {
                if (lists.removeFirstOrNull() == wipedAt) gate.await()
                emptyList<Payment>()
            }.whenever(sparkService).listPayments()
            var isRowRead = false
            doSuspendableAnswer {
                if (wipedAt == "the read of its row") gate.await()
                isRowRead = true
                Result.success(null)
            }.whenever(activityRepo).getActivity(any(), any())
            val cache = flow {
                val read = cacheData.value
                if (wipedAt == if (isRowRead) "a read after its row's" else "the read of its hold") gate.await()
                emit(read)
            }
            whenever(cacheStore.data).thenReturn(cache)
            doSuspendableAnswer {
                writes++
                if (wipedAt == "the write") gate.await()
                Result.success(Unit)
            }.whenever(activityRepo).upsertActivity(any())

            sparkEvents.emit(event)
            runCurrent()
            assertEquals(begun, writes, wipedAt)
            connectionRecovery.withIdentityChange { sut.wipe(0).getOrThrow() }
            gate.complete(Unit)
            runCurrent()

            assertEquals(begun, writes, wipedAt)
            assertEquals(emptyList(), told, wipedAt)
            assertNull(sut.settledSendEvent("hash"), wipedAt)
            // The next wallet can hold a send of the same invoice.
            verify(cacheStore, never()).removeSparkUncertainSend(any())
            verify(cacheStore, never()).removeSparkSendHash(any())
        }

        // Each next wallet is told of the same payment, once.
        repeat(2) { wallet ->
            repeat(2) { sparkEvents.emit(sent) }
            runCurrent()
            assertEquals(wallet + 1, told.size)
            connectionRecovery.withIdentityChange { sut.wipe(0).getOrThrow() }
        }
    }

    @Test
    fun `an event that waits behind another as its wallet is wiped isn't taken for the next wallet's`() = test {
        whenever(sparkService.isConnected).thenReturn(true)
        // Keeps as many as the service does.
        val waiting = MutableSharedFlow<SparkEvent>(extraBufferCapacity = 64)
        whenever(sparkService.events).thenReturn(waiting)
        val sut = createSut()
        sut.start(0).getOrThrow()
        val told = mutableListOf<Event>()
        backgroundScope.launch { sut.nodeEvents.collect { told += it } }
        val list = pausedList()
        val sent = SdkEvent.PaymentSucceeded(sentPayment(fees = 0))
        listOf(
            SdkEvent.PaymentSucceeded(receivedPayment()),
            sent,
            SdkEvent.PaymentSucceeded(receivedPayment()),
            SdkEvent.PaymentFailed(sentPayment(fees = 0).copy(status = PaymentStatus.FAILED)),
            SdkEvent.PaymentPending(sentPayment(fees = 0).copy(status = PaymentStatus.PENDING)),
            SdkEvent.PaymentMetadataUpdated(UsdtSpendingFixtures.payment()),
        ).forEach { waiting.emit(it) }
        runCurrent()

        connectionRecovery.withIdentityChange { sut.wipe(0).getOrThrow() }
        list.complete(emptyList())
        runCurrent()

        verify(activityRepo, never()).upsertActivity(any())
        assertEquals(emptyList(), told)

        waiting.emit(sent)
        runCurrent()
        assertIs<Event.PaymentSuccessful>(told.single())
    }

    @Test
    fun `what spark told around a wipe that failed before it reached spark is read again`() = test {
        whenever(sparkService.isConnected).thenReturn(true)
        whenever { sparkService.getInfo() }.thenReturn(info(900uL))
        val sut = createSut()
        sut.start(0).getOrThrow()
        val payment = receivedPayment()
        val before = connectionRecovery.currentGeneration()
        sut.setWiping(true)
        whenever { sparkService.listPayments() }.thenReturn(listOf(payment))
        whenever { sparkService.getInfo() }.thenReturn(info(1_900uL))

        val wipe = runCatching {
            connectionRecovery.withIdentityChange {
                sparkEvents.emit(SdkEvent.PaymentSucceeded(payment))
                error("The node didn't stop")
            }
        }
        sparkEvents.emit(SparkEvent(SdkEvent.PaymentSucceeded(payment), before))
        runCurrent()
        assertTrue(wipe.isFailure)
        verify(activityRepo, never()).upsertActivity(any())
        assertEquals(900uL, sut.state.value.balanceSats)

        sut.setWiping(false)
        runCurrent()
        verify(activityRepo).upsertActivity(any())
        assertEquals(1_900uL, sut.state.value.balanceSats)
    }

    @Test
    fun `a send that returns after a wipe changes and tells nothing in the next wallet`() = test {
        whenever(sparkService.getInfo()).thenReturn(info(10_000uL))
        whenever(sparkService.isConnected).thenReturn(true)
        val prepared = unexpiredPrepared()
        whenever { sparkService.prepareSend(any(), anyOrNull(), anyOrNull()) }.thenReturn(prepared)
        val timeout: suspend () -> Payment = { throw SdkException.Generic("timeout") }
        var call = timeout
        whenever { sparkService.send(any(), anyOrNull()) }.doSuspendableAnswer { call() }
        val store = CacheStore(InMemoryDataStore(AppCacheData()), clock)
        val sut = createSut(store)
        val told = mutableListOf<Event>()
        backgroundScope.launch { sut.nodeEvents.collect { told += it } }
        suspend fun hold() = assertIs<PaymentPendingException>(sut.payInvoice("lnbc1", 100uL).exceptionOrNull())
        suspend fun wipe() = connectionRecovery.withIdentityChange {
            sut.wipe(0).getOrThrow()
            store.reset()
        }
        val failed = sentPayment(fees = 0).copy(id = "hash-0", status = PaymentStatus.FAILED)
        for (isRetry in listOf(false, true)) {
            for (status in listOf(PaymentStatus.FAILED, PaymentStatus.COMPLETED, null)) {
                val case = "retry '$isRetry', status '$status'"
                sut.start(0).getOrThrow()
                if (isRetry) hold()
                val result = CompletableDeferred<Payment>()
                call = { result.await() }
                val sending = async { sut.payInvoice("lnbc1", 100uL) }
                runCurrent()

                wipe()
                call = timeout
                sut.start(0).getOrThrow()
                // The next wallet can hold a send of the same invoice, which only its own result ends.
                if (status != null) hold()
                val next = store.data.first()
                if (status != null) {
                    result.complete(failed.copy(status = status))
                } else {
                    result.completeExceptionally(SdkException.Generic("closed"))
                }
                sending.await()

                assertEquals(next, store.data.first(), case)
                assertEquals(emptyList(), told, case)
                wipe()
            }
        }
        verify(activityRepo, never()).upsertActivity(any())

        // The wipe can also overtake the result as its row is read or written.
        for (step in listOf("read", "failed read", "write", "failed write")) {
            sut.start(0).getOrThrow()
            hold()
            val row = CompletableDeferred<Unit>()
            whenever { activityRepo.getActivity(any(), any()) }.doSuspendableAnswer {
                if ("read" in step) row.await()
                if (step == "failed read") Result.failure(IllegalStateException("wiped")) else Result.success(null)
            }
            whenever { activityRepo.upsertActivity(any()) }.doSuspendableAnswer {
                row.await()
                if (step == "failed write") Result.failure(IllegalStateException("wiped")) else Result.success(Unit)
            }
            call = { failed }
            val sending = async { sut.payInvoice("lnbc1", 100uL) }
            runCurrent()
            wipe()
            call = timeout
            sut.start(0).getOrThrow()
            hold()
            // The next wallet's own entry, which a row saved for the wiped one must leave.
            if (step == "write") store.addSparkUnsavedOwnFailure(failed.id)
            val next = store.data.first()
            row.complete(Unit)
            sending.await()

            assertEquals(next, store.data.first(), step)
            assertEquals(emptyList(), told, step)
            wipe()
        }
        verify(activityRepo, times(4)).getActivity(any(), any())
        verify(activityRepo, times(2)).upsertActivity(any())
    }

    @Test
    fun `a held send that a wipe overtook as it settled isn't recorded or told in the next wallet`() = test {
        whenever(sparkService.isConnected).thenReturn(true)
        whenever { sparkService.getInfo() }.thenAnswer {
            info(10_000uL).copy(lastSyncedAt = now.epochSeconds.toULong())
        }
        val prepared = unexpiredPrepared()
        whenever { sparkService.prepareSend(any(), anyOrNull(), anyOrNull()) }.thenReturn(prepared)
        whenever { sparkService.send(any(), anyOrNull()) }.thenAnswer { throw SdkException.Generic("timeout") }
        val sut = createSut()
        val told = mutableListOf<Event>()
        backgroundScope.launch { sut.nodeEvents.collect { told += it } }
        // The wiped step of its settling: Spark lists its failure, or never had it when only its hold ends.
        for (wipedAt in listOf("its list", "the end of its hold", "the read of its row", "its write")) {
            val isListed = wipedAt != "the end of its hold"
            whenever { sparkService.listPayments() }.thenReturn(emptyList())
            sut.start(0).getOrThrow()
            assertIs<PaymentPendingException>(sut.payInvoice("lnbc1", 100uL).exceptionOrNull())
            advanceUntilIdle()
            val gate = CompletableDeferred<Unit>()
            var isEnded = false
            val own = sentPayment(fees = 0).copy(id = sentKey(), status = PaymentStatus.FAILED)
            if (!isListed) now += 2.hours
            doSuspendableAnswer {
                if (isEnded && wipedAt == "its list") gate.await()
                listOf(own).filter { isListed }
            }.whenever(sparkService).listPayments()
            doSuspendableAnswer {
                isEnded = true
                if (!isListed) gate.await()
            }.whenever(cacheStore).removeSparkUncertainSend(any())
            doSuspendableAnswer {
                if (isEnded && wipedAt == "the read of its row") gate.await()
                Result.success(null)
            }.whenever(activityRepo).getActivity(any(), any())
            var writes = 0
            doSuspendableAnswer {
                writes++
                gate.await()
                Result.success(Unit)
            }.whenever(activityRepo).upsertActivity(any())

            sparkEvents.emit(SdkEvent.Synced)
            runCurrent()
            assertTrue(isEnded, wipedAt)
            connectionRecovery.withIdentityChange { sut.wipe(0).getOrThrow() }
            gate.complete(Unit)
            runCurrent()

            assertEquals(if (wipedAt == "its write") 1 else 0, writes, wipedAt)
            assertEquals(emptyList(), told, wipedAt)
        }

        // The next wallet is told when the same payment is its own.
        val failed = sentPayment(fees = 0).copy(id = sentKey(), status = PaymentStatus.FAILED)
        sparkEvents.emit(SdkEvent.PaymentFailed(failed))
        runCurrent()
        assertIs<Event.PaymentFailed>(told.single())
    }

    @Test
    fun `the sync of the activities at a start ends with a wipe and is done anew by the next start`() = test {
        whenever(sparkService.isConnected).thenReturn(true)
        whenever { sparkService.getInfo() }.thenReturn(info(900uL))
        val hashes = listOf("first", "second")
        whenever { sparkService.listPayments() }
            .thenReturn(hashes.map { sentPayment(fees = 1).withHash(it).copy(id = it) })
        val steps = hashes + "released"
        // Wiped while each payment is recorded, and while the ended sends are released.
        for (last in 1..steps.size) {
            val wiped = CompletableDeferred<Unit>()
            val done = mutableListOf<String>()
            val onStep: suspend (String) -> Unit = { step ->
                done += step
                if (done.size == last) wiped.await()
            }
            doSuspendableAnswer {
                onStep(it.getArgument(0))
                Result.success(null)
            }.whenever(activityRepo).getActivity(any(), any())
            doSuspendableAnswer { onStep("released") }
                .whenever(cacheStore).trimSparkSendHashes(any(), any(), any(), any())
            val sut = createSut()
            val start = launch { sut.start(0) }
            runCurrent()

            connectionRecovery.withIdentityChange { sut.wipe(0).getOrThrow() }
            wiped.complete(Unit)
            start.join()
            assertEquals(steps.take(last), done)

            done.clear()
            sut.start(0).getOrThrow()
            assertEquals(steps, done)
        }
    }

    /** Holds Spark's next list back until it is completed; later ones are empty. */
    private fun pausedList(): CompletableDeferred<List<Payment>> {
        val list = CompletableDeferred<List<Payment>>()
        whenever { sparkService.listPayments() }
            .doSuspendableAnswer { if (list.isCompleted) emptyList() else list.await() }
        return list
    }

    private fun restoredCacheStore(): CacheStore {
        val cache = AppCacheData(sparkHistoryUnseededSince = now.epochSeconds, sparkRestoredAt = now.epochSeconds)
        return CacheStore(InMemoryDataStore(cache), clock)
    }

    private fun restartedWithoutSpark(cacheStore: CacheStore): SparkRepo {
        whenever(sparkService.isConnected).thenReturn(false)
        whenever { sparkService.listPayments() }.thenReturn(emptyList())
        return createSut(cacheStore)
    }

    private fun withdrawalTo(address: String, status: PaymentStatus) = contactWithdrawal().copy(
        id = "withdrawal-to-$address",
        status = status,
        details = PaymentDetails.Withdraw("to-$address", 0u, address),
    )

    @Test
    fun `refuses a withdrawal while an earlier one is unsettled`() = test {
        val sut = journaledSpark()
        cacheData.update { it.copy(pendingSparkWithdrawal = PendingSparkWithdrawal("bcrt1qcontact", 20_000uL, null)) }

        assertIs<SparkError.WithdrawalPending>(sut.withdraw("bcrt1qcontact", 20_000uL, null).exceptionOrNull())
        verify(sparkService, never()).send(any(), anyOrNull())
    }

    @Test
    fun `settles a journaled withdrawal from Spark's list on start`() = test {
        cacheData.update {
            it.copy(pendingSparkWithdrawal = PendingSparkWithdrawal("bcrt1qcontact", 20_000uL, "pubkycontact"))
        }
        whenever { sparkService.listPayments() }.thenReturn(listOf(contactWithdrawal()))

        journaledSpark()

        val activity = argumentCaptor<Activity>()
        verify(activityRepo).upsertActivity(activity.capture())
        assertEquals("pubkycontact", assertIs<Activity.Onchain>(activity.firstValue).v1.contact)
        assertNull(cacheData.value.pendingSparkWithdrawal)
    }

    @Test
    fun `a paykit withdrawal recorded after its outcome names the contact kept for it unless detached`() = test {
        whenever { sparkService.listPayments() }.thenReturn(listOf(contactWithdrawal()))
        val detached = setOf(scopedActivityId(WalletScope.default, "withdrawal"))

        for ((detachedContacts, contact) in listOf(emptySet<String>() to "pubkycontact", detached to null)) {
            clearInvocations(activityRepo)
            cacheData.value = AppCacheData(
                // A Paykit payment's withdrawal carries no contact of its own.
                pendingSparkWithdrawal = PendingSparkWithdrawal("bcrt1qcontact", 20_000uL, null),
                paykitPaymentContacts = mapOf("withdrawal" to "pubkycontact"),
                detachedActivityContacts = detachedContacts,
            )

            journaledSpark()

            val activity = argumentCaptor<Activity>()
            verify(activityRepo).upsertActivity(activity.capture())
            assertEquals(contact, assertIs<Activity.Onchain>(activity.firstValue).v1.contact)
        }
    }

    @Test
    fun `a pending contact withdrawal is no transfer to savings while its journal is open`() = test {
        cacheData.update {
            it.copy(pendingSparkWithdrawal = PendingSparkWithdrawal("bcrt1qcontact", 20_000uL, "pubkycontact"))
        }
        whenever { sparkService.listPayments() }
            .thenReturn(listOf(contactWithdrawal().copy(status = PaymentStatus.PENDING)))

        val sut = journaledSpark()

        assertEquals(
            emptyList(),
            sut.state.value.withdrawals,
            "The refresh on start runs before the contact's send is written, and the payment pays the contact",
        )
    }

    @Test
    fun `drops a journaled withdrawal Spark never sent`() = test {
        cacheData.update { it.copy(pendingSparkWithdrawal = PendingSparkWithdrawal("bcrt1qcontact", 20_000uL, null)) }
        journaledSpark()

        verify(activityRepo, never()).upsertActivity(any())
        assertNull(cacheData.value.pendingSparkWithdrawal)
    }

    @Test
    fun `keeps a journaled withdrawal while the sync on start never reached spark`() = test {
        cacheData.update { it.copy(pendingSparkWithdrawal = PendingSparkWithdrawal("bcrt1qcontact", 20_000uL, null)) }
        whenever { cacheStore.update(any()) }.doSuspendableAnswer {
            cacheData.update(it.getArgument<(AppCacheData) -> AppCacheData>(0))
        }
        whenever(sparkService.isConnected).thenReturn(true)
        // The sync call returns, but Spark could not reach its operators, so its list may lack the withdrawal.
        whenever { sparkService.getInfo() }
            .thenReturn(info(50_000uL).copy(lastSyncError = SyncError.Network("operators unreachable")))

        createSut().start(0).getOrThrow()

        assertNotNull(
            cacheData.value.pendingSparkWithdrawal,
            "A sync that never reached Spark can't show it never sent",
        )
    }

    @Test
    fun `keeps an unlisted withdrawal open until its grace period passes`() = test {
        val sut = journaledSpark()
        whenever(sparkService.send(any(), anyOrNull())).doSuspendableAnswer { throw SdkException.Generic("timeout") }

        assertTrue(sut.withdraw("bcrt1qcontact", 20_000uL, null).isFailure)

        assertEquals(now.epochSeconds, cacheData.value.pendingSparkWithdrawal?.startedAt)
        assertEquals(
            SparkWithdrawalOutcome.Unknown,
            sut.withdrawalOutcome("bcrt1qcontact", 20_000uL, emptySet()),
            "A sync right after the send may not list the withdrawal yet, so it is never released as unsent",
        )
        cacheData.update {
            it.copy(
                pendingSparkWithdrawal = it.pendingSparkWithdrawal?.copy(
                    startedAt = now.epochSeconds - 11.minutes.inWholeSeconds,
                ),
            )
        }
        sut.start(0).getOrThrow()
        assertNull(cacheData.value.pendingSparkWithdrawal)
    }

    @Test
    fun `an unlisted withdrawal closes only after a sync that succeeded past its grace period`() = test {
        val sut = journaledSpark()
        whenever(sparkService.send(any(), anyOrNull())).thenAnswer { throw SdkException.Generic("timeout") }
        assertTrue(sut.withdraw("bcrt1qcontact", 20_000uL, null).isFailure)
        val startedAt = now
        val lastSync = info(50_000uL).copy(lastSyncedAt = (startedAt + 9.minutes).epochSeconds.toULong())
        whenever(sparkService.getInfo()).thenReturn(lastSync)

        now = startedAt + 11.minutes
        sparkEvents.emit(SdkEvent.Synced)
        advanceUntilIdle()

        assertNotNull(cacheData.value.pendingSparkWithdrawal, "a sync during the grace period may not list it yet")

        whenever(sparkService.getInfo()).thenReturn(lastSync.copy(lastSyncedAt = now.epochSeconds.toULong()))
        sparkEvents.emit(SdkEvent.Synced)
        advanceUntilIdle()

        assertNull(cacheData.value.pendingSparkWithdrawal)
    }

    @Test
    fun `a sync whose list was read during an aged send never drops the withdrawal it returns`() = test {
        val sut = journaledSpark()
        whenever { sparkService.getInfo() }
            .thenReturn(info(50_000uL).copy(lastSyncedAt = (now + 1.hours).epochSeconds.toULong()))
        var isSending = false
        var listsDuringSend = 0
        val staleListRead = CompletableDeferred<Unit>()
        val staleListReturns = CompletableDeferred<Unit>()
        var journalWhileRecording: PendingSparkWithdrawal? = null
        whenever { sparkService.listPayments() }.doSuspendableAnswer {
            // The Synced handler's refresh lists first, then its journal settlement reads the list it settles from.
            if (isSending && ++listsDuringSend == 2) {
                staleListRead.complete(Unit)
                staleListReturns.await()
            }
            emptyList<Payment>()
        }
        whenever { sparkService.send(any(), anyOrNull()) }.doSuspendableAnswer {
            isSending = true
            now += 11.minutes
            backgroundScope.launch { sparkEvents.emit(SdkEvent.Synced) }
            staleListRead.await()
            isSending = false
            contactWithdrawal()
        }
        whenever { activityRepo.getActivity(eq("withdrawal"), any()) }.doSuspendableAnswer {
            // The stale list lands while the returned withdrawal is being recorded.
            staleListReturns.complete(Unit)
            withTimeoutOrNull(1.seconds) { cacheData.first { it.pendingSparkWithdrawal == null } }
            journalWhileRecording = cacheData.value.pendingSparkWithdrawal
            Result.success(null)
        }

        sut.withdraw("bcrt1qcontact", 20_000uL, "pubkycontact")
        advanceUntilIdle()

        assertTrue(staleListReturns.isCompleted)
        assertNotNull(journalWhileRecording, "a stale list must not drop the journal of a withdrawal being recorded")

        val activity = argumentCaptor<Activity>()
        verify(activityRepo).upsertActivity(activity.capture())
        assertEquals("pubkycontact", assertIs<Activity.Onchain>(activity.firstValue).v1.contact)
    }

    @Test
    fun `keeps an aged failed withdrawal's journal while spark lists its payment without withdrawal details`() = test {
        val sut = journaledSpark()
        whenever { sparkService.getInfo() }
            .thenReturn(info(50_000uL).copy(lastSyncedAt = (now + 1.hours).epochSeconds.toULong()))
        whenever(sparkService.send(any(), anyOrNull())).doSuspendableAnswer {
            val paymentId = cacheData.value.pendingSparkWithdrawal?.paymentId
            // Spark lists the committed withdrawal before its provider request maps it to withdrawal details.
            whenever { sparkService.listPayments() }.thenReturn(
                listOf(
                    contactWithdrawal().copy(id = paymentId.toString(), status = PaymentStatus.PENDING, details = null)
                )
            )
            now += 11.minutes
            throw SdkException.Generic("timeout")
        }

        assertTrue(sut.withdraw("bcrt1qcontact", 20_000uL, null).isFailure)

        assertNotNull(
            cacheData.value.pendingSparkWithdrawal,
            "a withdrawal Spark lists without its details may still pay out, so its journal stays open",
        )
    }

    @Test
    fun `drops an aged failed withdrawal's journal once spark fails its payment without withdrawal details`() = test {
        val sut = journaledSpark()
        whenever { sparkService.getInfo() }
            .thenReturn(info(50_000uL).copy(lastSyncedAt = (now + 1.hours).epochSeconds.toULong()))
        whenever(sparkService.send(any(), anyOrNull())).doSuspendableAnswer {
            val paymentId = cacheData.value.pendingSparkWithdrawal?.paymentId
            whenever { sparkService.listPayments() }.thenReturn(
                listOf(
                    contactWithdrawal().copy(id = paymentId.toString(), status = PaymentStatus.FAILED, details = null)
                )
            )
            now += 11.minutes
            throw SdkException.Generic("timeout")
        }

        assertTrue(sut.withdraw("bcrt1qcontact", 20_000uL, null).isFailure)

        assertNull(
            cacheData.value.pendingSparkWithdrawal,
            "a withdrawal Spark failed before it had withdrawal details never pays out, so its journal closes",
        )
    }

    @Test
    fun `keeps an aged failed withdrawal's journal while the sync after it never reached spark`() = test {
        val sut = journaledSpark()
        whenever(sparkService.send(any(), anyOrNull())).doSuspendableAnswer {
            now += 11.minutes
            throw SdkException.Generic("timeout")
        }
        // The sync call returns, but the SDK keeps the failed Spark sync in its info.
        whenever { sparkService.getInfo() }.thenReturn(
            info(50_000uL).copy(
                lastSyncError = SyncError.Network("operators unreachable"),
                lastSyncedAt = (now + 1.hours).epochSeconds.toULong(),
            )
        )

        assertTrue(sut.withdraw("bcrt1qcontact", 20_000uL, null).isFailure)

        assertNotNull(
            cacheData.value.pendingSparkWithdrawal,
            "A sync that never reached Spark can't show the aged withdrawal was never sent",
        )
    }

    @Test
    fun `a journal that closes tells the pending send how its withdrawal ended`() = test {
        val settlements = mutableListOf<SparkWithdrawalSettlement>()
        cacheData.update { it.copy(pendingSparkWithdrawal = PendingSparkWithdrawal("bcrt1qcontact", 20_000uL, null)) }
        whenever { sparkService.listPayments() }.thenReturn(listOf(contactWithdrawal()))
        val sut = createSut()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            sut.withdrawalSettlements.collect { settlements += it }
        }
        whenever { cacheStore.update(any()) }.doSuspendableAnswer {
            cacheData.update(it.getArgument<(AppCacheData) -> AppCacheData>(0))
        }
        whenever { sparkService.getInfo() }
            .thenReturn(info(50_000uL).copy(lastSyncedAt = now.epochSeconds.toULong()))
        whenever(sparkService.isConnected).thenReturn(true)

        sut.start(0).getOrThrow()
        cacheData.update { it.copy(pendingSparkWithdrawal = PendingSparkWithdrawal("bcrt1qcontact", 5_000uL, null)) }
        sut.start(0).getOrThrow()

        assertEquals(
            listOf(
                SparkWithdrawalSettlement("bcrt1qcontact", 20_000uL, "withdrawal"),
                SparkWithdrawalSettlement("bcrt1qcontact", 5_000uL, null),
            ),
            settlements,
        )
    }

    @Test
    fun `a sync in a long foreground session closes an expired unlisted withdrawal`() = test {
        val sut = journaledSpark()
        cacheData.update { it.copy(pendingSparkWithdrawal = PendingSparkWithdrawal("bcrt1qcontact", 20_000uL, null)) }
        whenever { sparkService.getInfo() }.thenReturn(info(50_000uL).copy(lastSyncedAt = now.epochSeconds.toULong()))

        sparkEvents.emit(SdkEvent.Synced)
        runCurrent()

        assertNull(cacheData.value.pendingSparkWithdrawal, "An expired journal must not block later withdrawals")
        assertNull(sut.withdraw("bcrt1qcontact", 20_000uL, null).exceptionOrNull() as? SparkError.WithdrawalPending)
    }

    @Test
    fun `a synced event after a sync that never reached spark keeps an expired unlisted withdrawal`() = test {
        journaledSpark()
        cacheData.update { it.copy(pendingSparkWithdrawal = PendingSparkWithdrawal("bcrt1qcontact", 20_000uL, null)) }
        // Spark emits Synced after a sync whose Spark leg failed too, and keeps that failure in its info.
        whenever { sparkService.getInfo() }.thenReturn(
            info(50_000uL).copy(
                lastSyncError = SyncError.Network("operators unreachable"),
                lastSyncedAt = now.epochSeconds.toULong(),
            )
        )

        sparkEvents.emit(SdkEvent.Synced)
        runCurrent()

        assertNotNull(
            cacheData.value.pendingSparkWithdrawal,
            "A sync that never reached Spark can't show the withdrawal was never sent",
        )
    }

    @Test
    fun `a payment event keeps the journal until spark lists the withdrawal`() = test {
        val sut = journaledSpark()
        cacheData.update {
            it.copy(pendingSparkWithdrawal = PendingSparkWithdrawal("bcrt1qcontact", 20_000uL, "pubkycontact"))
        }

        sparkEvents.emit(SdkEvent.PaymentSucceeded(contactWithdrawal()))
        runCurrent()

        verify(activityRepo).upsertActivity(any())
        assertEquals(
            SparkWithdrawalOutcome.Unknown,
            sut.withdrawalOutcome("bcrt1qcontact", 20_000uL, emptySet()),
            "A list that lags the event must not read the withdrawal as unsent",
        )
        whenever { sparkService.listPayments() }.thenReturn(listOf(contactWithdrawal()))
        sut.start(0).getOrThrow()
        assertNull(cacheData.value.pendingSparkWithdrawal)
    }

    @Test
    fun `a stale settle never clears a newer withdrawal's journal`() = test {
        val newer = PendingSparkWithdrawal("bcrt1qcontact", 30_000uL, "pubkycontact", startedAt = now.epochSeconds)
        cacheData.update {
            it.copy(pendingSparkWithdrawal = PendingSparkWithdrawal("bcrt1qcontact", 20_000uL, "pubkycontact"))
        }
        whenever { sparkService.listPayments() }.thenReturn(listOf(contactWithdrawal()))
        // Another settle closes the older journal and the newer withdrawal writes its own while this one saves.
        whenever { activityRepo.upsertActivity(any()) }.doSuspendableAnswer {
            cacheData.update { it.copy(pendingSparkWithdrawal = newer) }
            Result.success(Unit)
        }

        journaledSpark()

        assertEquals(newer, cacheData.value.pendingSparkWithdrawal, "Losing the newer journal could pay it twice")
    }

    @Test
    fun `a withdrawal that failed to save is written again on refresh and settles its journal once`() = test {
        cacheData.update {
            it.copy(pendingSparkWithdrawal = PendingSparkWithdrawal("bcrt1qcontact", 20_000uL, "pubkycontact"))
        }
        whenever { sparkService.listPayments() }.thenReturn(listOf(contactWithdrawal()))
        whenever { cacheStore.update(any()) }.doSuspendableAnswer {
            cacheData.update(it.getArgument<(AppCacheData) -> AppCacheData>(0))
        }
        whenever { activityRepo.upsertActivity(any()) }
            .thenReturn(Result.failure(IllegalStateException("write failed")), Result.success(Unit))
        whenever { sparkService.getInfo() }.thenReturn(info(50_000uL))
        whenever(sparkService.isConnected).thenReturn(true)
        val settlements = mutableListOf<SparkWithdrawalSettlement>()
        val sut = createSut()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            sut.withdrawalSettlements.collect { settlements += it }
        }

        sut.start(0).getOrThrow()
        assertEquals(
            PendingSparkWithdrawal("bcrt1qcontact", 20_000uL, "pubkycontact"),
            cacheData.value.pendingSparkWithdrawal,
            "A withdrawal whose activity failed to save keeps its journal",
        )
        sut.refreshState().getOrThrow()
        sut.refreshState().getOrThrow()

        verify(activityRepo, times(2)).upsertActivity(any())
        assertNull(cacheData.value.pendingSparkWithdrawal)
        assertEquals(listOf(SparkWithdrawalSettlement("bcrt1qcontact", 20_000uL, "withdrawal")), settlements)
    }

    @Test
    fun `a stale settle never tells the newer withdrawal's send it ended`() = test {
        // A retry to the same address and amount, so a settlement for the older one would read as the newer one's.
        val newer = PendingSparkWithdrawal(
            "bcrt1qcontact",
            20_000uL,
            "pubkycontact",
            earlierTxids = setOf("withdrawal"),
            startedAt = now.epochSeconds,
        )
        cacheData.update {
            it.copy(pendingSparkWithdrawal = PendingSparkWithdrawal("bcrt1qcontact", 20_000uL, "pubkycontact"))
        }
        whenever { sparkService.listPayments() }.thenReturn(listOf(contactWithdrawal()))
        whenever { cacheStore.update(any()) }.doSuspendableAnswer {
            cacheData.update(it.getArgument<(AppCacheData) -> AppCacheData>(0))
        }
        // Another settle closes the older journal and the newer withdrawal writes its own while this one saves.
        whenever { activityRepo.upsertActivity(any()) }.doSuspendableAnswer {
            cacheData.update { it.copy(pendingSparkWithdrawal = newer) }
            Result.success(Unit)
        }
        whenever { sparkService.getInfo() }.thenReturn(info(50_000uL))
        whenever(sparkService.isConnected).thenReturn(true)
        val settlements = mutableListOf<SparkWithdrawalSettlement>()
        val sut = createSut()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            sut.withdrawalSettlements.collect { settlements += it }
        }

        sut.start(0).getOrThrow()

        assertEquals(newer, cacheData.value.pendingSparkWithdrawal)
        assertEquals(emptyList(), settlements, "The older txid would settle the newer send still in flight")
    }

    @Test
    fun `keeps a journaled withdrawal Spark lists when its activity fails to save on start`() = test {
        cacheData.update {
            it.copy(pendingSparkWithdrawal = PendingSparkWithdrawal("bcrt1qcontact", 20_000uL, "pubkycontact"))
        }
        whenever { sparkService.listPayments() }.thenReturn(listOf(contactWithdrawal()))
        whenever { activityRepo.upsertActivity(any()) }.thenReturn(Result.failure(AppError("disk full")))

        journaledSpark()

        assertEquals("pubkycontact", cacheData.value.pendingSparkWithdrawal?.contact)
    }

    @Test
    fun `a withdrawal refused right before it sends writes no journal`() = test {
        val sut = journaledSpark()

        val result = sut.withdraw("bcrt1qcontact", 20_000uL, null, onBeforeSend = { false })

        assertIs<PaymentAbortedBeforeSend>(result.exceptionOrNull())
        verify(sparkService, never()).send(any(), anyOrNull())
        assertNull(cacheData.value.pendingSparkWithdrawal)
    }

    @Test
    fun `a withdrawal whose deadline passes before it sends never leaves`() = test {
        val sut = journaledSpark()

        val result = sut.withdraw(
            "bcrt1qcontact",
            20_000uL,
            null,
            paymentDeadlineAt = now + 1.minutes,
            onBeforeSend = {
                // The quote's deadline passes while the allowance and the request are checked.
                now += 2.minutes
                true
            },
        )

        assertIs<ServiceError.PaymentDeadlineExpired>(result.exceptionOrNull())
        verify(sparkService, never()).send(any(), anyOrNull())
        assertNull(cacheData.value.pendingSparkWithdrawal)
    }

    @Test
    fun `a withdrawal whose deadline passes while its journal is written never leaves`() = test {
        val sut = journaledSpark()
        whenever { cacheStore.update(any()) }.doSuspendableAnswer {
            cacheData.update(it.getArgument<(AppCacheData) -> AppCacheData>(0))
            if (cacheData.value.pendingSparkWithdrawal != null) now += 2.minutes
        }
        whenever { sparkService.send(any(), anyOrNull()) }.thenReturn(contactWithdrawal())

        val result = sut.withdraw("bcrt1qcontact", 20_000uL, null, paymentDeadlineAt = now + 1.minutes)

        assertIs<ServiceError.PaymentDeadlineExpired>(result.exceptionOrNull())
        verify(sparkService, never()).send(any(), anyOrNull())
        assertNull(cacheData.value.pendingSparkWithdrawal)
    }

    @Test
    fun `a withdrawal refused once its journal is written never leaves`() = test {
        val sut = journaledSpark()
        var isBlocked = false
        whenever(cacheStore.update(any())).doSuspendableAnswer {
            cacheData.update(it.getArgument<(AppCacheData) -> AppCacheData>(0))
            // The contact is blocked while the journal is written.
            if (cacheData.value.pendingSparkWithdrawal != null) isBlocked = true
        }
        whenever(sparkService.send(any(), anyOrNull())).thenReturn(contactWithdrawal())

        val result = sut.withdraw("bcrt1qcontact", 20_000uL, null, recheckBeforeSend = { !isBlocked })

        assertIs<ServiceError.PaymentStoppedAtSubmission>(result.exceptionOrNull())
        verify(sparkService, never()).send(any(), anyOrNull())
        assertNull(cacheData.value.pendingSparkWithdrawal)
    }

    @Test
    fun `a withdrawal refused once its journal is written stays refused when closing the journal fails`() = test {
        val sut = journaledSpark()
        whenever(cacheStore.update(any())).doSuspendableAnswer {
            // The journal opens, then closing it fails.
            if (cacheData.value.pendingSparkWithdrawal != null) throw IOException("disk full")
            cacheData.update(it.getArgument<(AppCacheData) -> AppCacheData>(0))
        }

        val result = sut.withdraw("bcrt1qcontact", 20_000uL, null, recheckBeforeSend = { false })

        assertIs<ServiceError.PaymentStoppedAtSubmission>(result.exceptionOrNull())
        verify(sparkService, never()).send(any(), anyOrNull())
    }

    @Test
    fun `a withdrawal whose proof is starting reads as in flight before its journal is written`() = test {
        val sut = journaledSpark()
        var outcomeWhileStarting: SparkWithdrawalOutcome? = null

        sut.withdraw("bcrt1qcontact", 20_000uL, null, onBeforeSend = {
            // A reconcile in this window must not drop the proof the send is about to pay.
            outcomeWhileStarting = sut.withdrawalOutcome("bcrt1qcontact", 20_000uL, emptySet())
            true
        })

        assertEquals(SparkWithdrawalOutcome.Unknown, outcomeWhileStarting)
    }

    @Test
    fun `a withdrawal spark returns as failed is not reported as sent`() = test {
        val sut = journaledSpark()
        val failed = contactWithdrawal().copy(status = PaymentStatus.FAILED)
        whenever(sparkService.send(any(), anyOrNull())).thenReturn(failed)
        whenever(sparkService.listPayments()).thenReturn(emptyList(), listOf(failed))

        val result = sut.withdraw("bcrt1qcontact", 20_000uL, "pubkycontact")

        assertNull(result.getOrNull())
        assertIs<SparkError.WithdrawalNotSent>(result.exceptionOrNull())
        assertNull(cacheData.value.pendingSparkWithdrawal)
        assertEquals(
            SparkWithdrawalOutcome.Unsent,
            sut.withdrawalOutcome("bcrt1qcontact", 20_000uL, emptySet()),
            "The proof, private list and allowance attempt are released as for any unsent withdrawal",
        )
    }

    @Test
    fun `a pending withdrawal stays open until spark completes it`() = test {
        val sut = journaledSpark()
        val pending = contactWithdrawal().copy(status = PaymentStatus.PENDING)
        whenever(sparkService.send(any(), anyOrNull())).thenReturn(pending)
        whenever(sparkService.listPayments()).thenReturn(emptyList(), listOf(pending))

        val result = sut.withdraw("bcrt1qcontact", 20_000uL, "pubkycontact")

        assertNull(result.getOrNull(), "Spark can still fail a withdrawal until its provider accepts the payout")
        assertEquals("pubkycontact", cacheData.value.pendingSparkWithdrawal?.contact)
        assertEquals(SparkWithdrawalOutcome.Unknown, sut.withdrawalOutcome("bcrt1qcontact", 20_000uL, emptySet()))

        whenever(sparkService.listPayments()).thenReturn(listOf(contactWithdrawal()))
        sut.start(0).getOrThrow()

        assertNull(cacheData.value.pendingSparkWithdrawal)
        assertEquals(
            SparkWithdrawalOutcome.Sent("withdrawal"),
            sut.withdrawalOutcome("bcrt1qcontact", 20_000uL, emptySet()),
        )
    }

    @Test
    fun `a withdrawal is found whichever way its address is written`() = test {
        val sut = journaledSpark()
        val address = "BCRT1QCONTACT"
        val prepared = sparkService.prepareSend("bcrt1qcontact", 20_000uL)
        whenever { sparkService.prepareSend(eq(address), eq(20_000uL), anyOrNull()) }.thenReturn(prepared)
        val pending = contactWithdrawal().copy(status = PaymentStatus.PENDING)
        whenever(sparkService.send(any(), anyOrNull())).thenReturn(pending)
        whenever(sparkService.listPayments()).thenReturn(emptyList(), listOf(pending))
        sut.withdraw(address, 20_000uL, "pubkycontact")
        assertTrue(sut.isWithdrawalSettling("bcrt1qcontact", contact = null))

        whenever(sparkService.listPayments()).thenReturn(listOf(contactWithdrawal()))
        // The second read keeps what Spark lists instead of what the attempt recorded.
        repeat(2) { sut.start(0).getOrThrow() }

        assertNull(cacheData.value.pendingSparkWithdrawal)
        assertEquals(
            SparkWithdrawalOutcome.Sent("withdrawal"),
            sut.withdrawalOutcome(address, 20_000uL, emptySet()),
        )
        assertEquals(setOf("withdrawal"), sut.withdrawalTxidsTo(address))
    }

    @Test
    fun `a pending withdrawal spark later fails closes as unsent`() = test {
        val sut = journaledSpark()
        val pending = contactWithdrawal().copy(status = PaymentStatus.PENDING)
        whenever(sparkService.send(any(), anyOrNull())).thenReturn(pending)
        whenever(sparkService.listPayments()).thenReturn(emptyList(), listOf(pending))
        sut.withdraw("bcrt1qcontact", 20_000uL, "pubkycontact")

        whenever(sparkService.listPayments()).thenReturn(listOf(pending.copy(status = PaymentStatus.FAILED)))
        sut.start(0).getOrThrow()

        assertNull(cacheData.value.pendingSparkWithdrawal)
        assertEquals(SparkWithdrawalOutcome.Unsent, sut.withdrawalOutcome("bcrt1qcontact", 20_000uL, emptySet()))
    }

    @Test
    fun `a withdrawal the balance can't cover with its fee is refused before its journal is written`() = test {
        val sut = journaledSpark()
        // One sat short of the 20,000 sats plus the 500 sats of fees quoted for it.
        whenever(sparkService.getInfo()).thenReturn(info(20_499uL))
        var hasStarted = false

        val result = sut.withdraw(
            "bcrt1qcontact",
            20_000uL,
            "pubkycontact",
            onBeforeSend = { true.also { hasStarted = true } },
        )

        assertIs<SparkError.SendRefused>(result.exceptionOrNull())
        assertFalse(hasStarted, "a refused withdrawal started its request's proof")
        assertNull(cacheData.value.pendingSparkWithdrawal)
        assertEquals(SparkWithdrawalOutcome.Unsent, sut.withdrawalOutcome("bcrt1qcontact", 20_000uL, emptySet()))
        verify(sparkService, never()).send(any(), anyOrNull())
    }

    @Test
    fun `a withdrawal the balance just covers with its fee is sent`() = test {
        val sut = journaledSpark()
        whenever(sparkService.getInfo()).thenReturn(info(20_500uL))
        whenever(sparkService.send(any(), anyOrNull())).thenReturn(contactWithdrawal())

        assertEquals("withdrawal", sut.withdraw("bcrt1qcontact", 20_000uL, "pubkycontact").getOrThrow())
    }

    @Test
    fun `a short balance inside a withdrawal's send keeps its journal open`() = test {
        val sut = journaledSpark()
        // Spark selects leaves again after an operator error, so the balance can be short as its transfer went out.
        whenever(sparkService.send(any(), anyOrNull())).thenAnswer { throw SdkException.InsufficientFunds(null) }

        val result = sut.withdraw("bcrt1qcontact", 20_000uL, "pubkycontact")

        assertIs<SdkException.InsufficientFunds>(result.exceptionOrNull())
        assertEquals("bcrt1qcontact", cacheData.value.pendingSparkWithdrawal?.address)
        assertEquals(SparkWithdrawalOutcome.Unknown, sut.withdrawalOutcome("bcrt1qcontact", 20_000uL, emptySet()))
        val second = sut.withdraw("bcrt1qcontact", 20_000uL, "pubkycontact")
        assertIs<SparkError.WithdrawalPending>(second.exceptionOrNull())
        verify(sparkService, times(1)).send(any(), anyOrNull())
    }

    @Test
    fun `a withdrawal spark refuses for a fee rise stays refused when closing its journal fails`() = test {
        val sut = journaledSpark()
        whenever(sparkService.send(any(), anyOrNull())).thenAnswer {
            whenever { cacheStore.update(any()) }.thenAnswer { throw IOException("disk full") }
            throw SdkException.InvalidInput(
                "The onchain fee rose to 900 sats at the slowest speed, above the 500 sats quoted for this payment. " +
                    "Please re-prepare the payment.",
            )
        }

        val result = sut.withdraw("bcrt1qcontact", 20_000uL, "pubkycontact")

        assertIs<SparkError.SendRefused>(result.exceptionOrNull())
    }

    @Test
    fun `a paykit withdrawal spark calls short once its send began stays open, and no swap pays it again`() = test {
        val spark = journaledSpark()
        // Spark selects leaves again after an operator error, so the balance can be short as its transfer went out.
        whenever(sparkService.send(any(), anyOrNull())).thenAnswer { throw SdkException.InsufficientFunds(null) }
        val swaps = mock<PubkySwapsRouteRepo> { on { isEnabled } doReturn true }
        val records = MapSerializer(String.serializer(), PaykitRailOnchainSend.serializer())
        val sends = PaykitRailOnchainSends(
            PaykitJsonFile(File(tempFolder.root, "onchain-sends.json"), records) { emptyMap() },
        )
        val spending = PaykitSpendingOnchain(spark, swaps, mock<PaykitHoldPayer>(), sends, clock)
        suspend fun send(attemptId: String, swapProvider: String?) = spending.send(
            address = "bcrt1qcontact",
            sats = 20_000uL,
            maxFeeSats = 500uL,
            attemptId = attemptId,
            note = "",
            contact = "pubkycontact",
            swapProvider = swapProvider,
            isWalletOpen = { true },
            onBegun = {},
            beforeSubmit = {},
            onTxid = {},
        )

        assertFailsWith<PaykitRailInDoubt> { send("attempt", swapProvider = null) }

        assertEquals(PaykitRailOnchainStatus.Pending, spending.status("attempt"))
        assertEquals(
            PaykitSpendingQuote.WithdrawalSettling,
            spending.quote("bcrt1qcontact", 20_000uL, "pubkycontact"),
        )
        val swap = assertFailsWith<PaykitRailNotSent> { send("retry", swapProvider = "provider") }
        assertEquals(PaykitPaymentFailure.WITHDRAWAL_SETTLING, swap.failure)
        verify(swaps, never()).route(any(), any(), any(), any(), anyOrNull())
        verify(swaps, never()).commit(any())
    }

    @Test
    fun `a withdrawal spark refuses for a fee that rose past its quote closes its journal at once`() = test {
        val sut = journaledSpark()
        whenever { sparkService.send(any(), anyOrNull()) }.thenAnswer {
            throw SdkException.InvalidInput(
                "The onchain fee rose to 900 sats at the slowest speed, above the 500 sats quoted for this payment. " +
                    "Please re-prepare the payment.",
            )
        }
        clearInvocations(sparkService)

        val result = sut.withdraw("bcrt1qcontact", 20_000uL, "pubkycontact")

        // Spark refreshes an expiring quote and checks its fee before it withdraws, so nothing left the wallet.
        assertIs<SparkError.SendRefused>(result.exceptionOrNull())
        assertNull(cacheData.value.pendingSparkWithdrawal)
        verify(sparkService, never()).syncWallet()
    }

    @Test
    fun `a withdrawal to a contact is not marked as a transfer`() = test {
        val sent = OnchainActivity.create(
            id = "withdrawal",
            txType = ActivityPaymentType.SENT,
            txId = "withdrawal",
            value = 20_000uL,
            fee = 500uL,
            address = "bcrt1qcontact",
            timestamp = 1uL,
        )
        whenever { sparkService.listPayments() }.thenReturn(listOf(contactWithdrawal()))
        val sut = journaledSpark()
        // Its send is recorded only after the refresh that listed it.
        whenever { activityRepo.getOnchainActivityByTxId(eq("withdrawal"), any()) }.thenReturn(sent)

        assertTrue(sut.markWithdrawalAsTransfer("withdrawal"))
        verify(activityRepo, never()).updateActivity(any(), any(), any())
    }

    @Test
    fun `the activity of a withdrawal that is a contact's or marked already is read once in a refresh`() = test {
        val activity = OnchainActivity.create(
            id = "withdrawal",
            txType = ActivityPaymentType.SENT,
            txId = "withdrawal",
            value = 20_000uL,
            fee = 500uL,
            address = "bcrt1qcontact",
            timestamp = 1uL,
        )
        whenever { sparkService.listPayments() }.thenReturn(listOf(contactWithdrawal()))
        val sut = journaledSpark()
        // The node gives an arrival an id of its own.
        val arrival = activity.copy(id = "node", txType = ActivityPaymentType.RECEIVED)
        for ((stored, looks) in mapOf(activity to 1, arrival.copy(isTransfer = true) to 1, arrival to 2, null to 2)) {
            // By the second look a contact's send can have been recorded.
            whenever { activityRepo.getOnchainActivityByTxId(eq("withdrawal"), any()) }.thenReturn(stored, activity)
            clearInvocations(activityRepo)

            sut.refreshState().getOrThrow()

            verifyBlocking(activityRepo, times(looks)) { getOnchainActivityByTxId(eq("withdrawal"), any()) }
            verifyBlocking(activityRepo, never()) { updateActivity(any(), any(), any()) }
        }

        // A look that fails ends no refresh and is made again.
        var looks = 0
        doSuspendableAnswer {
            if (looks++ == 0) throw AppError("busy")
            activity
        }.whenever(activityRepo).getOnchainActivityByTxId(eq("withdrawal"), any())
        sut.refreshState().getOrThrow()
        assertEquals(2, looks)
    }

    @Test
    fun `lists a withdrawal to a contact with the sends, not as a transfer to savings`() = test {
        val sent = OnchainActivity.create(
            id = "withdrawal",
            txType = ActivityPaymentType.SENT,
            txId = "withdrawal",
            value = 20_000uL,
            fee = 300uL,
            address = "bcrt1qcontact",
            timestamp = 1uL,
        )
        whenever { activityRepo.getOnchainActivityByTxId(eq("withdrawal"), any()) }.thenReturn(sent)
        whenever { sparkService.listPayments() }.thenReturn(listOf(contactWithdrawal()))

        val sut = journaledSpark()

        assertTrue(sut.state.value.withdrawals.isEmpty())
    }

    @Test
    fun `refuses a withdrawal whose fee rose above the confirmed debit`() = test {
        val sut = journaledSpark()

        val result = sut.withdraw("bcrt1qcontact", 20_000uL, null, maxDebitSats = 20_499uL)

        assertIs<SparkError.WithdrawalFeeChanged>(result.exceptionOrNull())
        verify(sparkService, never()).send(any(), anyOrNull())
        assertNull(cacheData.value.pendingSparkWithdrawal)
    }

    @Test
    fun `keeps the journal when the withdrawal's activity fails to save`() = test {
        val sut = journaledSpark()
        whenever { activityRepo.upsertActivity(any()) }.thenReturn(Result.failure(AppError("disk full")))
        whenever { sparkService.send(any(), anyOrNull()) }.thenReturn(contactWithdrawal())

        sut.withdraw("bcrt1qcontact", 20_000uL, "pubkycontact").getOrThrow()

        assertEquals("pubkycontact", cacheData.value.pendingSparkWithdrawal?.contact)
    }

    @Test
    fun `keeps the journal when the withdrawal's tags fail to save`() = test {
        val sut = journaledSpark()
        whenever { activityRepo.addTagsToActivity(any(), any(), any()) }
            .thenReturn(Result.failure(AppError("disk full")))
        whenever { sparkService.send(any(), anyOrNull()) }.thenReturn(contactWithdrawal())

        sut.withdraw("bcrt1qcontact", 20_000uL, "pubkycontact", tags = listOf("rent")).getOrThrow()

        assertEquals(listOf("rent"), cacheData.value.pendingSparkWithdrawal?.tags)
    }

    @Test
    fun `settles the journal of a deleted withdrawal it cannot tag`() = test {
        val sut = journaledSpark()
        whenever { activityRepo.upsertActivity(any()) }.thenReturn(Result.failure(ActivityDeletedError("withdrawal")))
        whenever { activityRepo.addTagsToActivity(any(), any(), any()) }
            .thenReturn(Result.failure(AppError("not found")))
        whenever { sparkService.send(any(), anyOrNull()) }.thenReturn(contactWithdrawal())

        sut.withdraw("bcrt1qcontact", 20_000uL, "pubkycontact", tags = listOf("rent")).getOrThrow()

        assertNull(cacheData.value.pendingSparkWithdrawal)
    }

    @Test
    fun `an earlier withdrawal to the same address never settles a new attempt`() = test {
        whenever { sparkService.listPayments() }.thenReturn(listOf(contactWithdrawal()))
        val sut = journaledSpark()
        cacheData.update {
            it.copy(
                pendingSparkWithdrawal = PendingSparkWithdrawal("bcrt1qcontact", 20_000uL, null, setOf("withdrawal")),
            )
        }

        assertEquals(
            SparkWithdrawalOutcome.Unknown,
            sut.withdrawalOutcome("bcrt1qcontact", 20_000uL, setOf("withdrawal")),
        )
        cacheData.update { it.copy(pendingSparkWithdrawal = null) }
        assertEquals(
            SparkWithdrawalOutcome.Unsent,
            sut.withdrawalOutcome("bcrt1qcontact", 20_000uL, setOf("withdrawal")),
        )
        assertEquals(
            SparkWithdrawalOutcome.Sent("withdrawal"),
            sut.withdrawalOutcome("bcrt1qcontact", 20_000uL, emptySet()),
        )
    }

    @Test
    fun `tags a recovered withdrawal with the tags picked on confirmation`() = test {
        whenever { activityRepo.addTagsToActivity(any(), any(), any()) }.thenReturn(Result.success(Unit))
        cacheData.update {
            it.copy(
                pendingSparkWithdrawal = PendingSparkWithdrawal("bcrt1qcontact", 20_000uL, null, tags = listOf("rent")),
            )
        }
        whenever { sparkService.listPayments() }.thenReturn(listOf(contactWithdrawal()))

        journaledSpark()

        verify(activityRepo).addTagsToActivity(eq("withdrawal"), eq(listOf("rent")), any())
        assertNull(cacheData.value.pendingSparkWithdrawal)
    }

    @Test
    fun `an older open journal refuses a new withdrawal before its proof can start`() = test {
        val sut = journaledSpark()
        cacheData.update { it.copy(pendingSparkWithdrawal = PendingSparkWithdrawal("bcrt1qcontact", 5_000uL, null)) }
        var checked = false

        val result = sut.withdraw("bcrt1qcontact", 20_000uL, null, onBeforeSend = {
            checked = true
            true
        })

        assertIs<SparkError.WithdrawalPending>(result.exceptionOrNull())
        assertFalse(checked)
        verify(sparkService, never()).prepareSend(any(), anyOrNull(), anyOrNull())
        assertEquals(5_000uL, cacheData.value.pendingSparkWithdrawal?.amountSats)
    }

    @Test
    fun `a second withdrawal started while the first prepares is refused`() = test {
        val sut = journaledSpark()
        val prepared = sparkService.prepareSend("bcrt1qcontact", 20_000uL, null)
        val prepareGate = CompletableDeferred<Unit>()
        whenever { sparkService.prepareSend(eq("bcrt1qcontact"), eq(20_000uL), anyOrNull()) }.doSuspendableAnswer {
            prepareGate.await()
            prepared
        }
        whenever { sparkService.send(any(), anyOrNull()) }.thenReturn(contactWithdrawal())
        val first = async { sut.withdraw("bcrt1qcontact", 20_000uL, "first") }
        runCurrent()

        val second = async { sut.withdraw("bcrt1qcontact", 20_000uL, "second") }
        runCurrent()
        prepareGate.complete(Unit)

        assertIs<SparkError.WithdrawalPending>(second.await().exceptionOrNull())
        assertEquals("withdrawal", first.await().getOrThrow())
        verify(sparkService, times(1)).send(any(), anyOrNull())
    }

    @Test
    fun `a foreground during an in-flight withdrawal keeps its journal until spark lists it`() = test {
        val sut = journaledSpark()
        val sendGate = CompletableDeferred<Unit>()
        whenever { sparkService.send(any(), anyOrNull()) }.doSuspendableAnswer {
            sendGate.await()
            contactWithdrawal()
        }
        val withdrawal = async { sut.withdraw("bcrt1qcontact", 20_000uL, "pubkycontact") }
        runCurrent()
        assertEquals("pubkycontact", cacheData.value.pendingSparkWithdrawal?.contact)

        var offline = true
        whenever { sparkService.syncWallet() }.thenAnswer { if (offline) throw SdkException.Generic("offline") }
        sut.start(0).getOrThrow()
        assertEquals("pubkycontact", cacheData.value.pendingSparkWithdrawal?.contact)
        offline = false
        sut.start(0).getOrThrow()
        assertEquals("pubkycontact", cacheData.value.pendingSparkWithdrawal?.contact)

        sendGate.complete(Unit)
        assertEquals("withdrawal", withdrawal.await().getOrThrow())

        assertNull(cacheData.value.pendingSparkWithdrawal)
        val activity = argumentCaptor<Activity>()
        verify(activityRepo).upsertActivity(activity.capture())
        assertEquals("pubkycontact", assertIs<Activity.Onchain>(activity.firstValue).v1.contact)
    }

    private suspend fun journaledSpark(): SparkRepo {
        whenever { cacheStore.update(any()) }.doSuspendableAnswer {
            cacheData.update(it.getArgument<(AppCacheData) -> AppCacheData>(0))
        }
        return readySpark(balanceSats = 50_000uL)
    }

    private fun contactWithdrawal() = sentPayment(fees = 300).copy(
        id = "withdrawal-payment",
        amount = BigInteger.valueOf(20_000),
        method = PaymentMethod.WITHDRAW,
        details = PaymentDetails.Withdraw("withdrawal", 0u, "bcrt1qcontact"),
    )

    private val contactEndpoint = PaykitEndpoint(methodId = "btc-regtest-p2wpkh", value = "bcrt1qcontact")

    private suspend fun readySpark(balanceSats: ULong, cacheStore: CacheStore = this.cacheStore): SparkRepo {
        whenever { sparkService.getInfo() }
            .thenAnswer { info(balanceSats).copy(lastSyncedAt = now.epochSeconds.toULong()) }
        val speed = SendOnchainSpeedFeeQuote(userFeeSat = 300uL, l1BroadcastFeeSat = 200uL)
        val prepared = mock<PrepareSendPaymentResponse>()
        whenever(prepared.paymentMethod).thenReturn(
            SendPaymentMethod.BitcoinAddress(
                address = mock<BitcoinAddressDetails>(),
                feeQuote = SendOnchainFeeQuote("quote", 1_900_000_000uL, speed, speed, speed, isEstimate = false),
            ),
        )
        whenever { sparkService.prepareSend(eq("bcrt1qcontact"), eq(20_000uL), anyOrNull()) }.thenReturn(prepared)
        whenever(sparkService.isConnected).thenReturn(true)
        return createSut(cacheStore).also { it.start(0).getOrThrow() }
    }

    @Test
    fun `skips an exit backup from another network`() = test {
        val sut = createSut()

        sut.restoreExitBackup(SparkExitBackupV1(createdAt = 1, network = "mainnet", exitState = "state"), 0)
            .getOrThrow()

        assertFalse(File(Env.sparkExitRestorePath(0)).exists())
    }

    @Test
    fun `lists a broadcast deposit as pending until Spark lists it`() = test {
        val sut = createSut()

        sut.onDepositBroadcast("txid", 2_500uL)

        val deposit = sut.state.value.deposits.single()
        assertEquals("txid", deposit.txid)
        assertEquals(false, deposit.isClaimed)
        assertEquals(2_500uL, sut.state.value.pendingDepositSats)
    }

    @Test
    fun `instant claims early at once when the offer is within the ceiling`() = test {
        listDeposit()
        whenever { sparkService.fetchClaimQuote("txid", 0u) }.thenReturn(quote(earlyFee = 300uL))
        whenever { sparkService.claimDeposit("txid", 0u, 500uL) }.thenReturn(ClaimDepositOutcome.Submitted)
        whenever { sparkService.listPayments() }.thenReturn(emptyList(), listOf(depositPayment()))
        val sut = createSut()

        sut.followDepositClaim("txid", SparkClaimSpeed.Instant, ceilingSats = 500uL)
        advanceUntilIdle()

        verify(sparkService).claimDeposit("txid", 0u, 500uL)
        assertEquals(SparkDepositClaim.Claimed, sut.depositClaims.value["txid"])
    }

    @Test
    fun `instant stops quoting once spark waits for the early claim, and clears its cap at the normal speed`() = test {
        listDeposit()
        // Spark keeps the ceiling as the cap, so it claims a later offer within it by itself.
        whenever { sparkService.fetchClaimQuote("txid", 0u) }.thenReturn(quote(earlyFee = 300uL))
        whenever { sparkService.claimDeposit("txid", 0u, 500uL) }
            .thenReturn(ClaimDepositOutcome.Deferred(ClaimDeferredReason.NoEarlyClaimAvailable))
        val sut = createSut()

        sut.followDepositClaim("txid", SparkClaimSpeed.Instant, ceilingSats = 500uL)
        advanceUntilIdle()

        verify(sparkService, times(1)).fetchClaimQuote("txid", 0u)
        verify(sparkService, times(1)).claimDeposit(any(), any(), any())
        verify(sparkService).claimDeposit("txid", 0u, 500uL)
        assertEquals(SparkDepositClaim.Unavailable, sut.depositClaims.value["txid"])
        // Shown at the normal speed, so Spark no longer claims it early within the ceiling.
        verify(sparkService).releaseDepositClaimFee("txid", 0u)
    }

    @Test
    fun `instant shows adding once spark claims a deposit it waited on`() = test {
        val deposit = DepositInfo("txid", 0u, 50_000uL, false, null, null, null, null, null, null)
        // Listed until Spark claims it early by itself, a few polls after it waited.
        whenever { sparkService.listUnclaimedDeposits() }
            .thenReturn(listOf(deposit), listOf(deposit), listOf(deposit), emptyList())
        whenever { sparkService.fetchClaimQuote("txid", 0u) }.thenReturn(quote(earlyFee = 300uL))
        whenever { sparkService.claimDeposit("txid", 0u, 500uL) }
            .thenReturn(ClaimDepositOutcome.Deferred(ClaimDeferredReason.NoEarlyClaimAvailable))
        val sut = createSut()

        sut.followDepositClaim("txid", SparkClaimSpeed.Instant, ceilingSats = 500uL)
        advanceUntilIdle()

        verify(sparkService, times(1)).claimDeposit("txid", 0u, 500uL)
        assertEquals(SparkDepositClaim.Adding, sut.depositClaims.value["txid"])
        verify(sparkService, never()).releaseDepositClaimFee(any(), any())
    }

    @Test
    fun `instant asks the user when the early fee is over the ceiling`() = test {
        listDeposit()
        whenever { sparkService.fetchClaimQuote("txid", 0u) }.thenReturn(quote(earlyFee = 900uL))
        val sut = createSut()

        sut.followDepositClaim("txid", SparkClaimSpeed.Instant, ceilingSats = 500uL)
        advanceUntilIdle()

        val claim = assertIs<SparkDepositClaim.Repriced>(sut.depositClaims.value["txid"])
        assertEquals(900uL, claim.offer.earlyFeeSats)
        verify(sparkService, never()).claimDeposit(any(), any(), any())
    }

    @Test
    fun `paying a repriced claim claims at the new fee`() = test {
        listDeposit()
        whenever { sparkService.fetchClaimQuote("txid", 0u) }.thenReturn(quote(earlyFee = 900uL))
        whenever { sparkService.claimDeposit("txid", 0u, 900uL) }.thenReturn(ClaimDepositOutcome.Submitted)
        val sut = createSut()
        sut.followDepositClaim("txid", SparkClaimSpeed.Instant, ceilingSats = 500uL)
        advanceUntilIdle()

        sut.payRepricedClaim("txid")
        advanceUntilIdle()

        verify(sparkService).claimDeposit("txid", 0u, 900uL)
        assertEquals(SparkDepositClaim.Adding, sut.depositClaims.value["txid"])
    }

    @Test
    fun `instant shows the new price when the claim comes back repriced`() = test {
        listDeposit()
        whenever { sparkService.fetchClaimQuote("txid", 0u) }.thenReturn(quote(earlyFee = 300uL))
        whenever { sparkService.claimDeposit("txid", 0u, 500uL) }.thenReturn(
            ClaimDepositOutcome.Deferred(
                ClaimDeferredReason.MaxFeeExceeded(requiredFeeSats = 600uL, maxFeeSats = 500uL)
            )
        )
        val sut = createSut()

        sut.followDepositClaim("txid", SparkClaimSpeed.Instant, ceilingSats = 500uL)
        advanceUntilIdle()

        val claim = assertIs<SparkDepositClaim.Repriced>(sut.depositClaims.value["txid"])
        assertEquals(600uL, claim.offer.earlyFeeSats)
    }

    @Test
    fun `wait after a claim time reprice clears the early claim cap`() = test {
        listDeposit()
        whenever { sparkService.fetchClaimQuote("txid", 0u) }.thenReturn(quote(earlyFee = 300uL))
        whenever { sparkService.claimDeposit("txid", 0u, 500uL) }.thenReturn(
            ClaimDepositOutcome.Deferred(
                ClaimDeferredReason.MaxFeeExceeded(requiredFeeSats = 600uL, maxFeeSats = 500uL)
            )
        )
        val sut = createSut()
        sut.followDepositClaim("txid", SparkClaimSpeed.Instant, ceilingSats = 500uL)
        advanceUntilIdle()

        sut.waitForMatureClaim("txid")
        advanceUntilIdle()

        assertEquals(SparkDepositClaim.Later, sut.depositClaims.value["txid"])
        verify(sparkService).releaseDepositClaimFee("txid", 0u)
    }

    @Test
    fun `wait clears the early claim cap again when another claim held the deposit`() = test {
        listDeposit()
        whenever { sparkService.fetchClaimQuote("txid", 0u) }.thenReturn(quote(earlyFee = 300uL))
        whenever { sparkService.claimDeposit("txid", 0u, 500uL) }.thenReturn(
            ClaimDepositOutcome.Deferred(
                ClaimDeferredReason.MaxFeeExceeded(requiredFeeSats = 600uL, maxFeeSats = 500uL)
            )
        )
        // The first call meets Spark's own sync claiming the deposit, which leaves the cap in place.
        whenever { sparkService.releaseDepositClaimFee("txid", 0u) }
            .thenAnswer { throw SdkException.DepositClaimInProgress("txid", 0u, "") }
            .thenReturn(Unit)
        val sut = createSut()
        sut.followDepositClaim("txid", SparkClaimSpeed.Instant, ceilingSats = 500uL)
        advanceUntilIdle()

        sut.waitForMatureClaim("txid")
        advanceUntilIdle()

        verify(sparkService, times(2)).releaseDepositClaimFee("txid", 0u)
    }

    @Test
    fun `a relaunch shows the changed fast transfer fee again before spark connects`() = test {
        listDeposit()
        whenever { sparkService.fetchClaimQuote("txid", 0u) }.thenReturn(quote(earlyFee = 900uL))
        val sent = createSut()
        sent.onDepositBroadcast("txid", 50_000uL)
        sent.followDepositClaim("txid", SparkClaimSpeed.Instant, ceilingSats = 500uL)
        advanceUntilIdle()
        val saved = Json.decodeFromString<AppCacheData>(Json.encodeToString(cacheData.value))

        cacheData.value = saved
        whenever { sparkService.connect(any(), any()) }.thenAnswer { throw IllegalStateException("offline") }
        val relaunched = createSut()
        relaunched.start(0)

        val claim = assertIs<SparkDepositClaim.Repriced>(relaunched.depositClaims.value["txid"])
        assertEquals(900uL, claim.offer.earlyFeeSats)
        assertEquals("txid", relaunched.state.value.inProgressDepositTxid)
    }

    @Test
    fun `a relaunch keeps the choice made over a changed fee`() = test {
        listDeposit()
        whenever { sparkService.fetchClaimQuote("txid", 0u) }.thenReturn(quote(earlyFee = 900uL))
        val sent = createSut()
        sent.onDepositBroadcast("txid", 50_000uL)
        sent.followDepositClaim("txid", SparkClaimSpeed.Instant, ceilingSats = 500uL)
        advanceUntilIdle()
        sent.waitForMatureClaim("txid")
        advanceUntilIdle()

        val relaunched = createSut()
        relaunched.start(0).getOrThrow()
        advanceUntilIdle()

        assertEquals(SparkDepositClaim.Later, relaunched.depositClaims.value["txid"])
        assertEquals(SparkClaimChoice.Waited, relaunched.claimChoices.value["txid"])
        verify(sparkService, never()).claimDeposit(any(), any(), any())
    }

    @Test
    fun `a relaunch resumes an instant claim at the fee ceiling the user approved`() = test {
        val sentDeposit = SparkSentDeposit(
            amountSats = 50_000uL,
            sentAt = now.epochSeconds,
            ceilingSats = 500uL,
            step = SparkSentDeposit.Step.Looking,
        )
        cacheData.value = AppCacheData(sparkSentDeposits = mapOf("txid" to sentDeposit))
        listDeposit()
        whenever { sparkService.fetchClaimQuote("txid", 0u) }.thenReturn(quote(earlyFee = 300uL))
        whenever { sparkService.claimDeposit("txid", 0u, 500uL) }.thenReturn(ClaimDepositOutcome.Submitted)
        val sut = createSut()

        sut.start(0).getOrThrow()
        advanceUntilIdle()

        verify(sparkService).claimDeposit("txid", 0u, 500uL)
        assertEquals(SparkDepositClaim.Adding, sut.depositClaims.value["txid"])
    }

    @Test
    fun `wait on a changed fee after a relaunch clears the early claim cap`() = test {
        listDeposit()
        whenever { sparkService.fetchClaimQuote("txid", 0u) }.thenReturn(quote(earlyFee = 300uL))
        whenever { sparkService.claimDeposit("txid", 0u, 500uL) }.thenReturn(
            ClaimDepositOutcome.Deferred(
                ClaimDeferredReason.MaxFeeExceeded(requiredFeeSats = 600uL, maxFeeSats = 500uL)
            )
        )
        val sent = createSut()
        sent.onDepositBroadcast("txid", 50_000uL)
        sent.followDepositClaim("txid", SparkClaimSpeed.Instant, ceilingSats = 500uL)
        advanceUntilIdle()

        val relaunched = createSut()
        relaunched.start(0).getOrThrow()
        relaunched.waitForMatureClaim("txid")
        advanceUntilIdle()

        verify(sparkService).releaseDepositClaimFee("txid", 0u)
    }

    @Test
    fun `a relaunch whose first refresh failed resumes the instant claim on a later refresh`() = test {
        val sentDeposit = SparkSentDeposit(
            amountSats = 50_000uL,
            sentAt = now.epochSeconds,
            ceilingSats = 500uL,
            step = SparkSentDeposit.Step.Looking,
        )
        cacheData.value = AppCacheData(sparkSentDeposits = mapOf("txid" to sentDeposit))
        listDeposit()
        whenever { sparkService.getInfo() }.thenAnswer { throw IllegalStateException("offline") }.thenReturn(info(0uL))
        whenever { sparkService.fetchClaimQuote("txid", 0u) }.thenReturn(quote(earlyFee = 300uL))
        whenever { sparkService.claimDeposit("txid", 0u, 500uL) }.thenReturn(ClaimDepositOutcome.Submitted)
        whenever(sparkService.isConnected).thenReturn(true)
        val sut = createSut()
        sut.start(0)
        advanceUntilIdle()

        sut.refreshState()
        advanceUntilIdle()

        verify(sparkService).claimDeposit("txid", 0u, 500uL)
    }

    @Test
    fun `a relaunch before the transfer followed its claim starts no instant claim`() = test {
        val sent = SparkSentDeposit(50_000uL, now.epochSeconds)
        cacheData.value = AppCacheData(sparkSentDeposits = mapOf("txid" to sent))
        listDeposit()
        whenever { sparkService.fetchClaimQuote("txid", 0u) }.thenReturn(quote(earlyFee = 300uL))
        val sut = createSut()

        sut.start(0).getOrThrow()
        advanceUntilIdle()

        verify(sparkService, never()).claimDeposit(any(), any(), any())
        assertNull(sut.depositClaims.value["txid"])
    }

    @Test
    fun `a sent deposit whose funding a fee bump replaced leaves the transfer banner`() = test {
        val sent = SparkSentDeposit(50_000uL, now.epochSeconds, walletId = "jade:wallet")
        cacheData.value = AppCacheData(sparkSentDeposits = mapOf("replaced" to sent))
        val replaced = OnchainActivity.create(
            id = "replaced",
            txType = ActivityPaymentType.SENT,
            txId = "replaced",
            value = 50_000uL,
            fee = 200uL,
            address = "bcrt1q",
            timestamp = 1uL,
            doesExist = false,
        )
        whenever { activityRepo.getOnchainActivityByTxId(eq("replaced"), eq("jade:wallet")) }.thenReturn(replaced)
        val sut = createSut()

        sut.start(0).getOrThrow()
        advanceUntilIdle()

        assertEquals(0uL, sut.state.value.pendingDepositSats)
        assertNull(sut.state.value.inProgressDepositTxid)
        assertTrue(cacheData.value.sparkSentDeposits.isEmpty())
    }

    @Test
    fun `the early claim output is saved before spark sets its fee cap`() = test {
        listDeposit()
        whenever { sparkService.fetchClaimQuote("txid", 0u) }.thenReturn(quote(earlyFee = 300uL))
        var savedVout: UInt? = null
        whenever { sparkService.claimDeposit("txid", 0u, 500uL) }.doSuspendableAnswer {
            savedVout = cacheData.value.sparkSentDeposits["txid"]?.earlyClaimVout
            ClaimDepositOutcome.Submitted
        }
        val sut = createSut()

        sut.onDepositBroadcast("txid", 50_000uL)
        sut.followDepositClaim("txid", SparkClaimSpeed.Instant, ceilingSats = 500uL)
        advanceUntilIdle()

        assertEquals(0u, savedVout, "A relaunch during the claim could not clear the cap it sets")
    }

    @Test
    fun `a relaunch drops a sent deposit spark never listed in two weeks`() = test {
        val sentAt = now.epochSeconds - 15.days.inWholeSeconds
        cacheData.value = AppCacheData(sparkSentDeposits = mapOf("txid" to SparkSentDeposit(50_000uL, sentAt)))
        val sut = createSut()

        sut.start(0).getOrThrow()
        advanceUntilIdle()

        assertNull(sut.depositClaims.value["txid"])
        assertNull(sut.state.value.inProgressDepositTxid)
        assertTrue(cacheData.value.sparkSentDeposits.isEmpty())
    }

    @Test
    fun `a claimed deposit is no longer kept for a relaunch`() = test {
        listDeposit()
        whenever { sparkService.fetchClaimQuote("txid", 0u) }.thenReturn(quote(earlyFee = 300uL))
        whenever { sparkService.claimDeposit("txid", 0u, 500uL) }.thenReturn(ClaimDepositOutcome.Submitted)
        whenever { sparkService.listPayments() }.thenReturn(emptyList(), listOf(depositPayment()))
        val sut = createSut()

        sut.onDepositBroadcast("txid", 50_000uL)
        sut.followDepositClaim("txid", SparkClaimSpeed.Instant, ceilingSats = 500uL)
        advanceUntilIdle()

        assertEquals(SparkDepositClaim.Claimed, sut.depositClaims.value["txid"])
        assertTrue(cacheData.value.sparkSentDeposits.isEmpty())
    }

    @Test
    fun `wait before any claim attempt leaves the deposit alone`() = test {
        listDeposit()
        whenever { sparkService.fetchClaimQuote("txid", 0u) }.thenReturn(quote(earlyFee = 900uL))
        val sut = createSut()
        sut.followDepositClaim("txid", SparkClaimSpeed.Instant, ceilingSats = 500uL)
        advanceUntilIdle()

        sut.waitForMatureClaim("txid")
        advanceUntilIdle()

        verify(sparkService, never()).releaseDepositClaimFee(any(), any())
    }

    @Test
    fun `attempted sends are unknown while spark can't list them`() = test {
        whenever(sparkService.isConnected).thenReturn(false)
        val sut = createSut()

        assertNull(sut.attemptedLightningPaymentHashes())

        whenever(sparkService.isConnected).thenReturn(true)
        whenever { sparkService.listPayments() }.thenAnswer { throw SdkException.Generic("offline") }
        assertNull(sut.attemptedLightningPaymentHashes())
    }

    @Test
    fun `instant is unavailable when Spark offers only the standard claim`() = test {
        listDeposit()
        whenever { sparkService.fetchClaimQuote("txid", 0u) }.thenReturn(quote(earlyFee = null))
        val sut = createSut()

        sut.followDepositClaim("txid", SparkClaimSpeed.Instant, ceilingSats = 500uL)
        advanceUntilIdle()

        assertEquals(SparkDepositClaim.Unavailable, sut.depositClaims.value["txid"])
        verify(sparkService, never()).claimDeposit(any(), any(), any())
    }

    @Test
    fun `instant is unavailable when the provider declines the early claim`() = test {
        listDeposit()
        whenever { sparkService.fetchClaimQuote("txid", 0u) }.thenReturn(quote(earlyFee = 300uL))
        whenever { sparkService.claimDeposit("txid", 0u, 500uL) }.thenReturn(
            ClaimDepositOutcome.Deferred(ClaimDeferredReason.ProviderDeclined("no"))
        )
        val sut = createSut()

        sut.followDepositClaim("txid", SparkClaimSpeed.Instant, ceilingSats = 500uL)
        advanceUntilIdle()

        assertEquals(SparkDepositClaim.Unavailable, sut.depositClaims.value["txid"])
    }

    @Test
    fun `later leaves the deposit to the claim at maturity`() = test {
        val sut = createSut()

        sut.followDepositClaim("txid", SparkClaimSpeed.Later, ceilingSats = 500uL)
        advanceUntilIdle()

        assertEquals(SparkDepositClaim.Later, sut.depositClaims.value["txid"])
        verify(sparkService, never()).listUnclaimedDeposits()
        verify(sparkService, never()).claimDeposit(any(), any(), any())
    }

    @Test
    fun `a later deposit reads as claimed once spark claims it`() = test {
        whenever(sparkService.isConnected).thenReturn(true)
        val sut = createSut()
        sut.start(0).getOrThrow()
        sut.followDepositClaim("txid", SparkClaimSpeed.Later, ceilingSats = 500uL)

        whenever { sparkService.listPayments() }.thenReturn(listOf(depositPayment()))
        sparkEvents.emit(SdkEvent.ClaimedDeposits(emptyList()))

        assertEquals(SparkDepositClaim.Claimed, sut.depositClaims.value["txid"])
    }

    @Test
    fun `a deposit shown with no claim followed, as after a relaunch, reads as claimed once spark claims it`() = test {
        whenever(sparkService.isConnected).thenReturn(true)
        val sut = createSut()
        sut.start(0).getOrThrow()
        sut.followShownDeposit("txid")
        assertEquals(SparkDepositClaim.Later, sut.depositClaims.value["txid"])

        whenever { sparkService.listPayments() }.thenReturn(listOf(depositPayment()))
        sparkEvents.emit(SdkEvent.ClaimedDeposits(emptyList()))

        assertEquals(SparkDepositClaim.Claimed, sut.depositClaims.value["txid"])
    }

    @Test
    fun `the choice over a changed fee is kept for a reopened status screen`() = test {
        listDeposit()
        whenever { sparkService.fetchClaimQuote("txid", 0u) }.thenReturn(quote(earlyFee = 900uL))
        val sut = createSut()
        sut.followDepositClaim("txid", SparkClaimSpeed.Instant, ceilingSats = 500uL)
        advanceUntilIdle()

        sut.waitForMatureClaim("txid")
        advanceUntilIdle()
        assertEquals(SparkClaimChoice.Waited, sut.claimChoices.value["txid"])

        sut.followShownDeposit("txid")
        assertEquals(SparkDepositClaim.Later, sut.depositClaims.value["txid"])
        assertEquals(SparkClaimChoice.Waited, sut.claimChoices.value["txid"])
    }

    @Test
    fun `approving a changed fee is kept for a reopened status screen`() = test {
        listDeposit()
        whenever { sparkService.fetchClaimQuote("txid", 0u) }.thenReturn(quote(earlyFee = 900uL))
        whenever { sparkService.claimDeposit("txid", 0u, 900uL) }.thenReturn(ClaimDepositOutcome.Submitted)
        val sut = createSut()
        sut.followDepositClaim("txid", SparkClaimSpeed.Instant, ceilingSats = 500uL)
        advanceUntilIdle()

        sut.payRepricedClaim("txid")
        advanceUntilIdle()

        assertEquals(SparkClaimChoice.Approved, sut.claimChoices.value["txid"])
    }

    @Test
    fun `a payment event settles even when the balance read fails`() = test {
        whenever(sparkService.isConnected).thenReturn(true)
        val sut = createSut()
        sut.start(0).getOrThrow()
        val events = mutableListOf<Event>()
        backgroundScope.launch { sut.nodeEvents.collect { events += it } }
        runCurrent()
        whenever { sparkService.getInfo() }.thenAnswer { throw SdkException.Generic("offline") }

        sparkEvents.emit(SdkEvent.PaymentSucceeded(sentPayment(fees = 1)))
        runCurrent()

        assertEquals("hash", assertIs<Event.PaymentSuccessful>(events.single()).paymentHash)
    }

    @Test
    fun `a completed send is told before its balance is read, and only what goes by that balance waits`() = test {
        val sut = readySpark(balanceSats = 50_000uL)
        val steps = mutableListOf<String>()
        doSuspendableAnswer { Result.success(Unit).also { steps += "recorded" } }
            .whenever(activityRepo).upsertActivity(any())
        doSuspendableAnswer { steps += "hold ended" }.whenever(cacheStore).removeSparkUncertainSend(any())
        backgroundScope.launch { sut.nodeEvents.collect { steps += "told" } }
        // Of the payments told by an event, whether the balance is read first.
        for ((event, isReadFirst) in mapOf(
            SdkEvent.PaymentSucceeded(sentPayment(fees = 1)) to false,
            SdkEvent.PaymentSucceeded(receivedPayment()) to true,
            SdkEvent.PaymentFailed(
                sentPayment(fees = 1).copy(id = "failed", status = PaymentStatus.FAILED).withHash("failed")
            ) to true,
        )) {
            steps.clear()
            val read = CompletableDeferred<Unit>()
            doSuspendableAnswer {
                read.await()
                info(40_000uL)
            }.whenever(sparkService).getInfo()

            sparkEvents.emit(event)
            runCurrent()
            val told = steps.toList()
            val next = launch {
                sut.awaitBalanceAfterSend()
                steps += "next at ${sut.state.value.balanceSats}"
            }
            runCurrent()
            val isWaiting = next.isActive
            read.complete(Unit)
            next.join()
            runCurrent()

            if (isReadFirst) {
                assertEquals(emptyList(), told)
                assertEquals("told", steps.last())
            } else {
                assertEquals(listOf("recorded", "hold ended", "told"), told)
                assertEquals("next at 40000", steps.last())
            }
            assertEquals(!isReadFirst, isWaiting)
        }
    }

    @Test
    fun `the balance is read after a completed send also when its settling fails, and whoever waits goes on`() = test {
        val sut = readySpark(balanceSats = 50_000uL)
        doSuspendableAnswer<Result<Activity?>> { throw IOException("disk") }
            .whenever(activityRepo).getActivity(any(), any())
        whenever { sparkService.getInfo() }.thenReturn(info(40_000uL))

        sparkEvents.emit(SdkEvent.PaymentSucceeded(sentPayment(fees = 1)))
        runCurrent()

        assertEquals(40_000uL, sut.state.value.balanceSats)
        whenever { sparkService.getInfo() }.thenAnswer { throw SdkException.Generic("offline") }
        sparkEvents.emit(SdkEvent.PaymentSucceeded(sentPayment(fees = 1).copy(id = "next")))
        runCurrent()
        val next = launch { sut.awaitBalanceAfterSend() }
        runCurrent()
        assertTrue(next.isCompleted)
    }

    @Test
    fun `a restore made before spark connects connects it and fails when spark rejects its exit data`() = test {
        var isConnected = false
        whenever(sparkService.isConnected).thenAnswer { isConnected }
        whenever { sparkService.connect(any(), any()) }.thenAnswer {
            isConnected = true
            true
        }
        whenever { sparkService.importExitState(any()) }.thenAnswer { throw SdkException.InvalidInput("bad") }
        val sut = createSut()

        val result = sut.restoreExitBackup(SparkExitBackupV1(createdAt = 1, network = "regtest", exitState = "s"), 0)

        assertIs<SdkException.InvalidInput>(result.exceptionOrNull())
        verify(sparkService, times(1)).importExitState("s")
        assertTrue(File(Env.sparkExitRestorePath(0)).exists())
    }

    @Test
    fun `a restore made before spark connects connects it and imports its exit data`() = test {
        var isConnected = false
        whenever(sparkService.isConnected).thenAnswer { isConnected }
        whenever { sparkService.connect(any(), any()) }.thenAnswer {
            isConnected = true
            true
        }
        whenever { sparkService.importExitState(any()) }.thenReturn(ImportUnilateralExitStateResponse(2u, 0u, 0u, 0u))
        val sut = createSut()

        val result = sut.restoreExitBackup(SparkExitBackupV1(createdAt = 1, network = "regtest", exitState = "s"), 0)

        assertTrue(result.isSuccess)
        verify(sparkService, times(1)).importExitState("s")
        assertFalse(File(Env.sparkExitRestorePath(0)).exists())
    }

    @Test
    fun `a restore spark can't connect for keeps its exit data staged for spark's start`() = test {
        whenever { sparkService.connect(any(), any()) }.thenAnswer { throw SdkException.Generic("offline") }
        val sut = createSut()

        val result = sut.restoreExitBackup(SparkExitBackupV1(createdAt = 1, network = "regtest", exitState = "s"), 0)

        assertTrue(result.isSuccess)
        verify(sparkService).connect(0, false)
        verify(sparkService, never()).importExitState(any())
        assertTrue(File(Env.sparkExitRestorePath(0)).exists())
    }

    @Test
    fun `a restore staged while spark's start imports older data keeps and imports its own`() = test {
        File(Env.sparkExitRestorePath(0)).apply { parentFile?.mkdirs() }.writeText("old")
        val importing = CompletableDeferred<Unit>()
        whenever(sparkService.isConnected).thenReturn(true)
        whenever { sparkService.importExitState(any()) }.doSuspendableAnswer {
            if (it.getArgument<String>(0) == "old") importing.await()
            ImportUnilateralExitStateResponse(1u, 0u, 0u, 0u)
        }
        val sut = createSut()
        val start = async { sut.start(0) }
        runCurrent()
        val restore = async {
            sut.restoreExitBackup(SparkExitBackupV1(createdAt = 1, network = "regtest", exitState = "new"), 0)
        }
        runCurrent()

        importing.complete(Unit)

        assertTrue(restore.await().isSuccess)
        start.await().getOrThrow()
        verify(sparkService).importExitState("new")
    }

    @Test
    fun `a restore that connects spark handles its events before the wallet starts`() = test {
        var isConnected = false
        whenever(sparkService.isConnected).thenAnswer { isConnected }
        whenever { sparkService.connect(any(), any()) }.thenAnswer {
            isConnected = true
            true
        }
        whenever { sparkService.importExitState(any()) }.thenReturn(ImportUnilateralExitStateResponse(2u, 0u, 0u, 0u))
        val sut = createSut()
        val events = mutableListOf<Event>()
        backgroundScope.launch { sut.nodeEvents.collect { events += it } }
        sut.restoreExitBackup(SparkExitBackupV1(createdAt = 1, network = "regtest", exitState = "s"), 0).getOrThrow()

        sparkEvents.emit(SdkEvent.PaymentSucceeded(sentPayment(fees = 0)))
        advanceUntilIdle()

        assertEquals("hash", assertIs<Event.PaymentSuccessful>(events.single()).paymentHash)
    }

    @Test
    fun `a restore whose exit data spark rejects fails and keeps it staged`() = test {
        whenever(sparkService.isConnected).thenReturn(true)
        whenever { sparkService.importExitState(any()) }.thenAnswer { throw SdkException.Generic("bad state") }
        val sut = createSut()

        val result = sut.restoreExitBackup(SparkExitBackupV1(createdAt = 1, network = "regtest", exitState = "s"), 0)

        assertTrue(result.isFailure)
        assertTrue(File(Env.sparkExitRestorePath(0)).exists())
    }

    @Test
    fun `staged exit data spark rejects as invalid reads as rejected and stays until discarded`() = test {
        whenever { sparkService.importExitState(any()) }.thenAnswer { throw SdkException.InvalidInput("bad") }
        val sut = createSut()
        sut.restoreExitBackup(SparkExitBackupV1(createdAt = 1, network = "regtest", exitState = "s"), 0)
        whenever(sparkService.isConnected).thenReturn(true)

        assertEquals(StagedExitImport.Rejected("s", "regtest"), sut.importStagedExitState())
        sut.discardStagedExitState("other")
        assertTrue(File(Env.sparkExitRestorePath(0)).exists())
        sut.discardStagedExitState("s")
        assertFalse(File(Env.sparkExitRestorePath(0)).exists())
    }

    @Test
    fun `dropping rejected staged exit data asks for the stored backup to be merged again`() = test {
        val sut = createSut()
        sut.mergeRemoteExitBackup(null).getOrThrow()
        assertTrue(sut.hasMergedRemoteExitState)

        sut.discardStagedExitState("s")

        assertFalse(sut.hasMergedRemoteExitState)
    }

    @Test
    fun `merging stored exit data that imports leaves syncs Spark to reconcile them`() = test {
        whenever(sparkService.isConnected).thenReturn(true)
        whenever { sparkService.exportExitState() }.thenReturn("clean")
        val sut = createSut()
        sut.start(0).getOrThrow()
        clearInvocations(sparkService)
        var balanceAfterSync = 3_407uL
        whenever { sparkService.importExitState("stored") }
            .thenReturn(ImportUnilateralExitStateResponse(14u, 0u, 0u, 0u))
        whenever { sparkService.getInfo() }.thenAnswer { info(balanceAfterSync) }
        whenever { sparkService.syncWallet() }.thenAnswer {
            balanceAfterSync = 1_544uL
        }

        sut.mergeRemoteExitBackup(SparkExitBackupV1(createdAt = 1, network = "regtest", exitState = "stored"))
            .getOrThrow()

        inOrder(sparkService) {
            verify(sparkService).importExitState("stored")
            verify(sparkService).syncWallet()
        }
        assertTrue(sut.hasMergedRemoteExitState)
        assertEquals(1_544uL, sut.state.value.balanceSats)
        assertEquals("clean", sut.exitBackup().getOrThrow()?.exitState)
    }

    @Test
    fun `merging stored exit data that imports no leaves skips an extra sync`() = test {
        whenever(sparkService.isConnected).thenReturn(true)
        val sut = createSut()
        sut.start(0).getOrThrow()
        clearInvocations(sparkService)
        whenever { sparkService.importExitState("stored") }
            .thenReturn(ImportUnilateralExitStateResponse(0u, 0u, 0u, 0u))

        sut.mergeRemoteExitBackup(SparkExitBackupV1(createdAt = 1, network = "regtest", exitState = "stored"))
            .getOrThrow()

        verify(sparkService).importExitState("stored")
        verify(sparkService, never()).syncWallet()
        assertTrue(sut.hasMergedRemoteExitState)
    }

    @Test
    fun `merging stored exit data defers export when reconciliation sync fails until a later clean sync`() = test {
        whenever(sparkService.isConnected).thenReturn(true)
        whenever { sparkService.exportExitState() }.thenReturn("clean")
        val sut = createSut()
        sut.start(0).getOrThrow()
        clearInvocations(sparkService)
        whenever { sparkService.importExitState("stored") }
            .thenReturn(ImportUnilateralExitStateResponse(14u, 0u, 0u, 0u))
        var offline = true
        whenever { sparkService.syncWallet() }.thenAnswer {
            if (offline) throw SdkException.Generic("offline")
        }

        val merged = sut.mergeRemoteExitBackup(
            SparkExitBackupV1(createdAt = 1, network = "regtest", exitState = "stored"),
        )

        assertIs<SparkExitBackupDeferred>(merged.exceptionOrNull())
        assertTrue(sut.hasMergedRemoteExitState)
        assertNull(sut.exitBackup().getOrThrow())

        // A Synced event whose sync began at or before the import cannot clear the unreconciled import.
        val generationBeforeStaleSync = sut.exitStateGeneration.value
        whenever { sparkService.getInfo() }.thenReturn(info(3_407uL).copy(lastSyncedAt = now.epochSeconds.toULong()))
        sparkEvents.emit(SdkEvent.Synced)
        advanceUntilIdle()
        assertEquals(generationBeforeStaleSync, sut.exitStateGeneration.value)
        assertNull(sut.exitBackup().getOrThrow())

        // A later clean sync after the import reconciles it and re-signals exit backup readiness.
        offline = false
        now += 60.seconds
        whenever { sparkService.getInfo() }.thenReturn(info(1_544uL).copy(lastSyncedAt = now.epochSeconds.toULong()))
        sparkEvents.emit(SdkEvent.Synced)
        advanceUntilIdle()

        assertTrue(sut.exitStateGeneration.value > generationBeforeStaleSync)
        assertEquals("clean", sut.exitBackup().getOrThrow()?.exitState)
    }

    @Test
    fun `merging stored exit data defers export when reconciliation sync reports a sync error`() = test {
        whenever(sparkService.isConnected).thenReturn(true)
        whenever { sparkService.exportExitState() }.thenReturn("clean")
        val sut = createSut()
        sut.start(0).getOrThrow()
        clearInvocations(sparkService)
        whenever { sparkService.importExitState("stored") }
            .thenReturn(ImportUnilateralExitStateResponse(14u, 0u, 0u, 0u))
        var syncError: SyncError? = SyncError.Network("operators unreachable")
        whenever { sparkService.getInfo() }.thenAnswer { info(3_407uL).copy(lastSyncError = syncError) }

        val merged = sut.mergeRemoteExitBackup(
            SparkExitBackupV1(createdAt = 1, network = "regtest", exitState = "stored"),
        )

        assertIs<SparkExitBackupDeferred>(merged.exceptionOrNull())
        assertTrue(sut.hasMergedRemoteExitState)
        assertNull(sut.exitBackup().getOrThrow())

        // Once operators recover, an explicit backup retry reconciles and exports cleanly.
        syncError = null
        assertEquals("clean", sut.exitBackup().getOrThrow()?.exitState)
    }

    @Test
    fun `merging stored exit data waits for an active leaf optimization before reconciling`() = test {
        whenever(sparkService.isConnected).thenReturn(true)
        whenever { sparkService.exportExitState() }.thenReturn("clean")
        val sut = createSut()
        sut.start(0).getOrThrow()
        clearInvocations(sparkService)
        whenever { sparkService.importExitState("stored") }
            .thenReturn(ImportUnilateralExitStateResponse(4u, 0u, 0u, 0u))
        sparkEvents.emit(SdkEvent.AutoOptimization(AutoOptimizationEvent.Started(2u)))
        runCurrent()

        val merge = async {
            sut.mergeRemoteExitBackup(SparkExitBackupV1(createdAt = 1, network = "regtest", exitState = "stored"))
        }
        runCurrent()
        verify(sparkService).importExitState("stored")
        verify(sparkService, never()).syncWallet()

        sparkEvents.emit(SdkEvent.AutoOptimization(AutoOptimizationEvent.Completed))
        advanceUntilIdle()

        assertTrue(merge.await().isSuccess)
        verify(sparkService).syncWallet()
        assertEquals("clean", sut.exitBackup().getOrThrow()?.exitState)
    }

    @Test
    fun `merging stored exit data defers export when a leaf optimization overlaps the reconciliation sync`() = test {
        whenever(sparkService.isConnected).thenReturn(true)
        whenever { sparkService.exportExitState() }.thenReturn("clean")
        val sut = createSut()
        sut.start(0).getOrThrow()
        clearInvocations(sparkService)
        whenever { sparkService.importExitState("stored") }
            .thenReturn(ImportUnilateralExitStateResponse(4u, 0u, 0u, 0u))
        var overlap = true
        whenever { sparkService.syncWallet() }.doSuspendableAnswer {
            if (overlap) {
                sparkEvents.emit(SdkEvent.AutoOptimization(AutoOptimizationEvent.Started(1u)))
                sparkEvents.emit(SdkEvent.AutoOptimization(AutoOptimizationEvent.Completed))
                runCurrent()
            }
        }

        val merged = sut.mergeRemoteExitBackup(
            SparkExitBackupV1(createdAt = 1, network = "regtest", exitState = "stored"),
        )

        assertIs<SparkExitBackupDeferred>(merged.exceptionOrNull())
        assertTrue(sut.hasMergedRemoteExitState)

        // Retry after the overlapping optimization finishes reconciles cleanly.
        overlap = false
        assertEquals("clean", sut.exitBackup().getOrThrow()?.exitState)
    }

    @Test
    fun `importing staged exit data while connected reconciles imported leaves with a sync`() = test {
        whenever { sparkService.importExitState("s") }
            .thenReturn(ImportUnilateralExitStateResponse(3u, 0u, 0u, 0u))
        val sut = createSut()
        sut.restoreExitBackup(SparkExitBackupV1(createdAt = 1, network = "regtest", exitState = "s"), 0).getOrThrow()
        whenever(sparkService.isConnected).thenReturn(true)
        clearInvocations(sparkService)

        assertEquals(StagedExitImport.Imported, sut.importStagedExitState())

        inOrder(sparkService) {
            verify(sparkService).importExitState("s")
            verify(sparkService).syncWallet()
        }
    }

    @Test
    fun `incoming payment during delayed reconciliation never shows stale overstatement and surfaces once`() = test {
        whenever(sparkService.isConnected).thenReturn(true)
        whenever { sparkService.exportExitState() }.thenReturn("clean")
        var sdkBalance = 1_544uL
        whenever { sparkService.getInfo() }.thenAnswer { info(sdkBalance) }
        val sut = createSut()
        sut.start(0).getOrThrow()
        assertEquals(1_544uL, sut.state.value.balanceSats)
        assertEquals(1_540uL, sut.state.value.sendableSats)
        clearInvocations(sparkService)
        val events = mutableListOf<Event>()
        backgroundScope.launch { sut.nodeEvents.collect { events += it } }
        whenever { sparkService.importExitState("stored") }
            .thenReturn(ImportUnilateralExitStateResponse(14u, 0u, 0u, 0u))
        val syncStarted = CompletableDeferred<Unit>()
        val releaseSync = CompletableDeferred<Unit>()
        whenever { sparkService.syncWallet() }.doSuspendableAnswer {
            syncStarted.complete(Unit)
            releaseSync.await()
            sdkBalance = 1_644uL
        }

        val merge = async {
            sut.mergeRemoteExitBackup(SparkExitBackupV1(createdAt = 1, network = "regtest", exitState = "stored"))
        }
        advanceTimeBy(10.milliseconds)
        runCurrent()
        assertTrue(syncStarted.isCompleted)
        assertFalse(merge.isCompleted)

        // Incoming 100 sats arrives while SDK sums live + 14 resurrected spent leaves (3,407).
        sdkBalance = 3_407uL
        sparkEvents.emit(SdkEvent.PaymentSucceeded(receivedPayment().copy(amount = BigInteger.valueOf(100))))
        runCurrent()

        // No stale overstatement shown or sendable, no guessed arithmetic, and incoming event arrives once.
        assertEquals(1_544uL, sut.state.value.balanceSats)
        assertEquals(1_540uL, sut.state.value.sendableSats)
        assertFalse(sut.canSend(1_600uL))
        assertFalse(sut.state.value.isBalanceCurrent)
        assertEquals(100_000uL, assertIs<Event.PaymentReceived>(events.single()).amountMsat)
        assertFalse(merge.isCompleted)

        // Once operator sync finishes, reconciled 1,644 balance appears and incoming event is not duplicated.
        releaseSync.complete(Unit)
        advanceUntilIdle()
        merge.await().getOrThrow()

        assertEquals(1_644uL, sut.state.value.balanceSats)
        assertEquals(1_639uL, sut.state.value.sendableSats)
        assertTrue(sut.state.value.isBalanceCurrent)
        assertEquals(1, events.size)
        assertEquals("clean", sut.exitBackup().getOrThrow()?.exitState)
    }

    @Test
    fun `stalled reconciliation shares one 30 s bound across idle wait and sync without exporting stale leaves`() =
        test {
            whenever(sparkService.isConnected).thenReturn(true)
            whenever { sparkService.exportExitState() }.thenReturn("clean")
            var sdkBalance = 1_544uL
            whenever { sparkService.getInfo() }.thenAnswer { info(sdkBalance) }
            val sut = createSut()
            sut.start(0).getOrThrow()
            clearInvocations(sparkService)
            whenever { sparkService.importExitState("stored") }
                .thenReturn(ImportUnilateralExitStateResponse(14u, 0u, 0u, 0u))
            sparkEvents.emit(SdkEvent.AutoOptimization(AutoOptimizationEvent.Started(1u)))
            runCurrent()
            val syncStarted = CompletableDeferred<Unit>()
            var stallSync = true
            whenever { sparkService.syncWallet() }.doSuspendableAnswer {
                syncStarted.complete(Unit)
                if (stallSync) awaitCancellation()
            }

            val merge = async {
                sut.mergeRemoteExitBackup(SparkExitBackupV1(createdAt = 1, network = "regtest", exitState = "stored"))
            }
            // 20 s optimization + >10 s sync exceeds the single 30 s bound (does not wait 60 s).
            advanceTimeBy(20.seconds)
            runCurrent()
            assertFalse(syncStarted.isCompleted)
            sparkEvents.emit(SdkEvent.AutoOptimization(AutoOptimizationEvent.Completed))
            advanceTimeBy(10.milliseconds)
            runCurrent()
            assertTrue(syncStarted.isCompleted)
            assertFalse(merge.isCompleted)

            advanceTimeBy(10.seconds)
            runCurrent()
            assertIs<SparkExitBackupDeferred>(merge.await().exceptionOrNull())
            assertTrue(sut.hasMergedRemoteExitState)

            // Stale leaves stay unexportable while operators remain stalled, then export cleanly after a later sync.
            sdkBalance = 3_407uL
            sut.refreshState().getOrThrow()
            assertEquals(1_544uL, sut.state.value.balanceSats)
            val deferredExport = async { sut.exitBackup() }
            advanceTimeBy(31.seconds)
            runCurrent()
            assertNull(deferredExport.await().getOrThrow())

            stallSync = false
            now += 60.seconds
            sdkBalance = 1_644uL
            whenever { sparkService.getInfo() }.thenReturn(
                info(1_644uL).copy(lastSyncedAt = now.epochSeconds.toULong()),
            )
            sparkEvents.emit(SdkEvent.Synced)
            advanceUntilIdle()
            assertEquals(1_644uL, sut.state.value.balanceSats)
            assertEquals("clean", sut.exitBackup().getOrThrow()?.exitState)
        }

    @Test
    fun `exitBackup refuses export when an emergency exit starts during reconciliation sync`() = test {
        whenever(sparkService.isConnected).thenReturn(true)
        whenever { sparkService.exportExitState() }.thenReturn("clean")
        val sut = createSut()
        sut.start(0).getOrThrow()
        clearInvocations(sparkService)
        whenever { sparkService.importExitState("stored") }
            .thenReturn(ImportUnilateralExitStateResponse(14u, 0u, 0u, 0u))
        var failFirst = true
        val syncStarted = CompletableDeferred<Unit>()
        val releaseSync = CompletableDeferred<Unit>()
        whenever { sparkService.syncWallet() }.doSuspendableAnswer {
            if (failFirst) throw SdkException.Generic("offline")
            syncStarted.complete(Unit)
            releaseSync.await()
        }
        assertIs<SparkExitBackupDeferred>(
            sut.mergeRemoteExitBackup(SparkExitBackupV1(createdAt = 1, network = "regtest", exitState = "stored"))
                .exceptionOrNull(),
        )

        failFirst = false
        val export = async { sut.exitBackup() }
        advanceTimeBy(10.milliseconds)
        runCurrent()
        assertTrue(syncStarted.isCompleted)

        sut.holdForExit()
        releaseSync.complete(Unit)
        advanceUntilIdle()

        assertNull(export.await().getOrThrow())
        verify(sparkService, never()).exportExitState()
    }

    @Test
    fun `exitBackup refuses export when the wallet is wiped during reconciliation sync`() = test {
        whenever(sparkService.isConnected).thenReturn(true)
        whenever { sparkService.exportExitState() }.thenReturn("clean")
        val sut = createSut()
        sut.start(0).getOrThrow()
        clearInvocations(sparkService)
        whenever { sparkService.importExitState("stored") }
            .thenReturn(ImportUnilateralExitStateResponse(14u, 0u, 0u, 0u))
        var failFirst = true
        val syncStarted = CompletableDeferred<Unit>()
        val releaseSync = CompletableDeferred<Unit>()
        whenever { sparkService.syncWallet() }.doSuspendableAnswer {
            if (failFirst) throw SdkException.Generic("offline")
            syncStarted.complete(Unit)
            releaseSync.await()
        }
        assertIs<SparkExitBackupDeferred>(
            sut.mergeRemoteExitBackup(SparkExitBackupV1(createdAt = 1, network = "regtest", exitState = "stored"))
                .exceptionOrNull(),
        )

        failFirst = false
        val export = async { sut.exitBackup() }
        advanceTimeBy(10.milliseconds)
        runCurrent()
        assertTrue(syncStarted.isCompleted)

        connectionRecovery.withIdentityChange { sut.wipe(0).getOrThrow() }
        releaseSync.complete(Unit)
        advanceUntilIdle()

        assertNull(export.await().getOrThrow())
        assertFalse(sut.hasMergedRemoteExitState)
        verify(sparkService, never()).exportExitState()
    }

    @Test
    fun `merging stored exit data defers export when a spend overlaps the reconciliation sync`() = test {
        whenever(sparkService.isConnected).thenReturn(true)
        whenever { sparkService.exportExitState() }.thenReturn("clean")
        whenever { sparkService.getInfo() }.thenReturn(info(10_000uL))
        whenever { sparkService.prepareSend(any(), anyOrNull(), anyOrNull()) }
            .thenReturn(withdrawal(expiresAt = now.epochSeconds.toULong() + 600uL))
        whenever { sparkService.send(any(), anyOrNull()) }.thenReturn(sentPayment(fees = 500))
        val sut = createSut()
        sut.start(0).getOrThrow()
        clearInvocations(sparkService)
        whenever { sparkService.importExitState("stored") }
            .thenReturn(ImportUnilateralExitStateResponse(4u, 0u, 0u, 0u))
        var overlap = true
        whenever { sparkService.syncWallet() }.doSuspendableAnswer {
            if (overlap) {
                sut.withdrawAll(ADDRESS, confirmedFeeSats = 500uL).getOrThrow()
            }
        }

        val merged = sut.mergeRemoteExitBackup(
            SparkExitBackupV1(createdAt = 1, network = "regtest", exitState = "stored"),
        )

        assertIs<SparkExitBackupDeferred>(merged.exceptionOrNull())
        assertTrue(sut.hasMergedRemoteExitState)

        overlap = false
        assertEquals("clean", sut.exitBackup().getOrThrow()?.exitState)
    }

    @Test
    fun `offline restore and restart keeps imported exit state without blocking start until a clean sync`() = test {
        whenever(sparkService.isConnected).thenReturn(true)
        whenever { sparkService.exportExitState() }.thenReturn("clean")
        whenever { sparkService.importExitState("restored") }
            .thenReturn(ImportUnilateralExitStateResponse(5u, 0u, 0u, 0u))
        var offline = true
        whenever { sparkService.syncWallet() }.thenAnswer {
            if (offline) throw SdkException.Generic("offline")
        }
        val sut = createSut()

        // Restore imports locally for offline unilateral exit without requiring operator connectivity.
        sut.restoreExitBackup(SparkExitBackupV1(createdAt = 1, network = "regtest", exitState = "restored"), 0)
            .getOrThrow()
        verify(sparkService).importExitState("restored")
        verify(sparkService, never()).syncWallet()

        // Restarting offline succeeds without holding up wallet start, and defers export until reconciled.
        sut.start(0).getOrThrow()
        assertFalse(File(Env.sparkExitRestorePath(0)).exists())
        assertNull(sut.exitBackup().getOrThrow())

        offline = false
        now += 60.seconds
        whenever { sparkService.getInfo() }.thenReturn(info(1_544uL).copy(lastSyncedAt = now.epochSeconds.toULong()))
        sparkEvents.emit(SdkEvent.Synced)
        advanceUntilIdle()

        assertEquals("clean", sut.exitBackup().getOrThrow()?.exitState)
    }

    @Test
    fun `normal startup without staged exit data runs no extra sync or exit export deferral`() = test {
        whenever(sparkService.isConnected).thenReturn(true)
        whenever { sparkService.exportExitState() }.thenReturn("clean")
        val sut = createSut()

        sut.start(0).getOrThrow()

        verify(sparkService, never()).importExitState(any())
        verify(sparkService, times(1)).syncWallet()
        assertEquals("clean", sut.exitBackup().getOrThrow()?.exitState)
        verify(sparkService, times(1)).syncWallet()
    }

    @Test
    fun `restore whose first sync fails or overlaps optimization keeps funds visible and sendable`() = test {
        whenever(sparkService.isConnected).thenReturn(true)
        whenever { sparkService.getInfo() }.thenReturn(info(1_544uL))
        whenever { sparkService.importExitState("restored") }
            .thenReturn(ImportUnilateralExitStateResponse(5u, 0u, 0u, 0u))
        var syncAction: suspend () -> Unit = { throw SdkException.Generic("offline") }
        whenever { sparkService.syncWallet() }.doSuspendableAnswer { syncAction() }

        // Case 1: restore whose first sync fails offline still shows balance and allows sending.
        val offlineSut = createSut()
        offlineSut.restoreExitBackup(SparkExitBackupV1(createdAt = 1, network = "regtest", exitState = "restored"), 0)
            .getOrThrow()
        offlineSut.start(0).getOrThrow()
        assertEquals(1_544uL, offlineSut.state.value.balanceSats)
        assertTrue(offlineSut.canSend(1_000uL))
        assertFalse(offlineSut.state.value.hasReadState)
        assertFalse(offlineSut.state.value.hasReadSinceSync)

        // Case 2: restore whose first sync overlaps an optimization still keeps balance non-zero and sendable.
        val overlappingSut = createSut()
        syncAction = {
            sparkEvents.emit(SdkEvent.AutoOptimization(AutoOptimizationEvent.Started(1u)))
            sparkEvents.emit(SdkEvent.AutoOptimization(AutoOptimizationEvent.Completed))
            runCurrent()
        }
        overlappingSut.restoreExitBackup(
            SparkExitBackupV1(createdAt = 1, network = "regtest", exitState = "restored"),
            0,
        ).getOrThrow()
        overlappingSut.start(0).getOrThrow()
        assertEquals(1_544uL, overlappingSut.state.value.balanceSats)
        assertTrue(overlappingSut.canSend(1_000uL))
        assertFalse(overlappingSut.state.value.hasReadState)
        assertFalse(overlappingSut.state.value.hasReadSinceSync)
    }

    @Test
    fun `normal start refreshes balance before signaling exit backup generation`() = test {
        whenever(sparkService.isConnected).thenReturn(true)
        whenever { sparkService.getInfo() }.thenReturn(info(1_544uL))
        val sut = createSut()
        var balanceWhenSignaled: ULong? = null
        var hasReadWhenSignaled: Boolean? = null
        val collect = backgroundScope.launch {
            sut.exitStateGeneration.collect { generation ->
                if (generation > 0L) {
                    balanceWhenSignaled = sut.state.value.balanceSats
                    hasReadWhenSignaled = sut.state.value.hasReadState
                }
            }
        }
        runCurrent()

        sut.start(0).getOrThrow()
        runCurrent()
        collect.cancel()

        assertEquals(1_544uL, balanceWhenSignaled)
        assertEquals(true, hasReadWhenSignaled)
        assertTrue(sut.canSend(1_000uL))
    }

    @Test
    fun `start still signals exit backup generation when its initial refresh fails`() = test {
        whenever(sparkService.isConnected).thenReturn(true)
        whenever { sparkService.getInfo() }.thenAnswer { throw SdkException.Generic("read failed") }
        val sut = createSut()
        val generationBefore = sut.exitStateGeneration.value

        val result = sut.start(0)

        assertTrue(result.isFailure)
        assertTrue(sut.state.value.hasStartFailed)
        assertEquals(generationBefore + 1, sut.exitStateGeneration.value)
    }

    @Test
    fun `foreground start reconciling a deferred exit import signals exit backup generation`() = test {
        whenever(sparkService.isConnected).thenReturn(true)
        whenever { sparkService.exportExitState() }.thenReturn("clean")
        whenever { sparkService.getInfo() }.thenReturn(info(1_544uL))
        val sut = createSut()
        sut.start(0).getOrThrow()
        whenever { sparkService.importExitState("stored") }
            .thenReturn(ImportUnilateralExitStateResponse(14u, 0u, 0u, 0u))
        var failSync = true
        whenever { sparkService.syncWallet() }.doSuspendableAnswer {
            if (failSync) throw SdkException.Generic("offline")
        }
        assertIs<SparkExitBackupDeferred>(
            sut.mergeRemoteExitBackup(SparkExitBackupV1(createdAt = 1, network = "regtest", exitState = "stored"))
                .exceptionOrNull(),
        )
        // Spark stayed connected across backgrounding, so the next start sees connect() return false.
        whenever { sparkService.connect(any(), any()) }.thenReturn(false)
        failSync = false
        val generationBefore = sut.exitStateGeneration.value

        sut.start(0).getOrThrow()

        assertEquals(generationBefore + 1, sut.exitStateGeneration.value)
        assertEquals("clean", sut.exitBackup().getOrThrow()?.exitState)
    }

    @Test
    fun `foreground start does not clear unreconciled exit import when activity was already running before sync`() =
        test {
            whenever(sparkService.isConnected).thenReturn(true)
            whenever { sparkService.exportExitState() }.thenReturn("clean")
            whenever { sparkService.getInfo() }.thenReturn(info(1_544uL))
            val sut = createSut()
            sut.start(0).getOrThrow()
            whenever { sparkService.connect(any(), any()) }.thenReturn(false)
            whenever { sparkService.importExitState("stored") }
                .thenReturn(ImportUnilateralExitStateResponse(14u, 0u, 0u, 0u))

            // Case 1: a spend already in flight before syncAfterConnecting starts finishes before syncWallet returns.
            var syncAction: suspend () -> Unit = { throw SdkException.Generic("offline") }
            whenever { sparkService.syncWallet() }.doSuspendableAnswer { syncAction() }
            assertIs<SparkExitBackupDeferred>(
                sut.mergeRemoteExitBackup(SparkExitBackupV1(createdAt = 1, network = "regtest", exitState = "stored"))
                    .exceptionOrNull(),
            )
            val sendEntered = CompletableDeferred<Unit>()
            val releaseSend = CompletableDeferred<Unit>()
            whenever { sparkService.prepareSend(any(), anyOrNull(), anyOrNull()) }
                .thenReturn(withdrawal(expiresAt = now.epochSeconds.toULong() + 600uL, amountSats = 200))
            whenever { sparkService.send(any(), anyOrNull()) }.doSuspendableAnswer {
                sendEntered.complete(Unit)
                releaseSend.await()
                sentPayment(fees = 0).copy(amount = BigInteger.valueOf(200))
            }
            val withdrawal = async { sut.withdrawAll(ADDRESS, confirmedFeeSats = 500uL) }
            sendEntered.await()
            val generationBeforeSpendSync = sut.exitStateGeneration.value
            syncAction = {
                releaseSend.complete(Unit)
                withdrawal.await().getOrThrow()
            }

            sut.start(0).getOrThrow()

            assertEquals(generationBeforeSpendSync, sut.exitStateGeneration.value)
            syncAction = { throw SdkException.Generic("offline") }
            assertNull(sut.exitBackup().getOrThrow())

            // Case 2: an optimization already running before syncAfterConnecting ends via Skipped during syncWallet.
            sparkEvents.emit(SdkEvent.AutoOptimization(AutoOptimizationEvent.Started(1u)))
            runCurrent()
            val generationBeforeOptSync = sut.exitStateGeneration.value
            syncAction = {
                sparkEvents.emit(SdkEvent.AutoOptimization(AutoOptimizationEvent.Skipped))
                runCurrent()
            }

            sut.start(0).getOrThrow()

            assertEquals(generationBeforeOptSync, sut.exitStateGeneration.value)
            syncAction = { throw SdkException.Generic("offline") }
            assertNull(sut.exitBackup().getOrThrow())

            // Once idle before and during sync, reconciliation clears and export succeeds.
            syncAction = {}
            sut.start(0).getOrThrow()
            assertEquals(generationBeforeOptSync + 1, sut.exitStateGeneration.value)
            assertEquals("clean", sut.exitBackup().getOrThrow()?.exitState)
        }

    @Test
    fun `exitBackup refuses export while an import is in flight or overlaps exportExitState`() = test {
        whenever(sparkService.isConnected).thenReturn(true)
        whenever { sparkService.getInfo() }.thenReturn(info(1_544uL))
        val sut = createSut()
        sut.start(0).getOrThrow()

        // Case 1: export is refused before exportExitState runs while an import is still in flight.
        val importEntered = CompletableDeferred<Unit>()
        val releaseImport = CompletableDeferred<Unit>()
        whenever { sparkService.importExitState("stored") }.doSuspendableAnswer {
            importEntered.complete(Unit)
            releaseImport.await()
            ImportUnilateralExitStateResponse(0u, 0u, 0u, 0u)
        }
        val merge = async {
            sut.mergeRemoteExitBackup(SparkExitBackupV1(createdAt = 1, network = "regtest", exitState = "stored"))
        }
        importEntered.await()

        assertNull(sut.exitBackup().getOrThrow())
        verify(sparkService, never()).exportExitState()

        releaseImport.complete(Unit)
        merge.await().getOrThrow()

        // Case 2: an export overlapping an import that starts and finishes during exportExitState is dropped.
        val exportEntered = CompletableDeferred<Unit>()
        val releaseExport = CompletableDeferred<String>()
        var blockExport = true
        whenever { sparkService.exportExitState() }.doSuspendableAnswer {
            if (blockExport) {
                exportEntered.complete(Unit)
                releaseExport.await()
            } else {
                "clean"
            }
        }
        whenever { sparkService.importExitState("overlap") }
            .thenReturn(ImportUnilateralExitStateResponse(0u, 0u, 0u, 0u))

        val overlappingExport = async { sut.exitBackup() }
        exportEntered.await()
        sut.mergeRemoteExitBackup(SparkExitBackupV1(createdAt = 2, network = "regtest", exitState = "overlap"))
            .getOrThrow()
        releaseExport.complete("stale-during-import")

        assertNull(overlappingExport.await().getOrThrow())

        blockExport = false
        assertEquals("clean", sut.exitBackup().getOrThrow()?.exitState)
    }

    @Test
    fun `receiving funds during a zero-leaf exit import refreshes Spending once the import finishes`() = test {
        whenever(sparkService.isConnected).thenReturn(true)
        var sdkBalance = 1_544uL
        whenever { sparkService.getInfo() }.thenAnswer { info(sdkBalance) }
        val sut = createSut()
        sut.start(0).getOrThrow()
        assertEquals(1_544uL, sut.state.value.balanceSats)
        assertTrue(sut.state.value.isBalanceCurrent)
        clearInvocations(sparkService)

        val importEntered = CompletableDeferred<Unit>()
        val releaseImport = CompletableDeferred<Unit>()
        whenever { sparkService.importExitState("duplicate") }.doSuspendableAnswer {
            importEntered.complete(Unit)
            releaseImport.await()
            ImportUnilateralExitStateResponse(0u, 0u, 0u, 0u)
        }

        val merge = async {
            sut.mergeRemoteExitBackup(SparkExitBackupV1(createdAt = 1, network = "regtest", exitState = "duplicate"))
        }
        importEntered.await()

        sdkBalance = 1_644uL
        sparkEvents.emit(SdkEvent.PaymentSucceeded(receivedPayment().copy(amount = BigInteger.valueOf(100))))
        runCurrent()
        assertEquals(1_544uL, sut.state.value.balanceSats)
        assertFalse(sut.state.value.isBalanceCurrent)

        releaseImport.complete(Unit)
        merge.await().getOrThrow()
        advanceUntilIdle()

        assertEquals(1_644uL, sut.state.value.balanceSats)
        assertTrue(sut.state.value.isBalanceCurrent)
        verify(sparkService, never()).syncWallet()
    }

    @Test
    fun `a failed import during the repeated balance read still reconciles a received payment`() = test {
        reconcileAfterAFailedImport(isReadFailing = false)
    }

    @Test
    fun `a failed import and a failed repeated balance read still reconcile a received payment`() = test {
        reconcileAfterAFailedImport(isReadFailing = true)
    }

    /** A payment comes in, and its balance read is repeated while a second import fails after a partial write. */
    private suspend fun TestScope.reconcileAfterAFailedImport(isReadFailing: Boolean) {
        whenever(sparkService.isConnected).thenReturn(true)
        var sdkBalance = 1_544uL
        whenever { sparkService.getInfo() }.thenAnswer { info(sdkBalance) }
        val sut = createSut()
        sut.start(0).getOrThrow()
        advanceUntilIdle()
        clearInvocations(sparkService)

        val firstRead = CompletableDeferred<Unit>()
        val repeatedRead = CompletableDeferred<Unit>()
        var reads = 0
        whenever { sparkService.listUnclaimedDeposits() }.doSuspendableAnswer {
            when (++reads) {
                1 -> firstRead.await()
                2 -> {
                    repeatedRead.await()
                    if (isReadFailing) throw SdkException.Generic("read failed")
                }
            }
            emptyList()
        }
        whenever { sparkService.importExitState("duplicate") }
            .thenReturn(ImportUnilateralExitStateResponse(0u, 0u, 0u, 0u))
        whenever { sparkService.importExitState("partial") }.doSuspendableAnswer {
            sdkBalance = 3_507uL
            throw SdkException.Generic("partial write")
        }
        val releaseSync = CompletableDeferred<Unit>()
        whenever { sparkService.syncWallet() }.doSuspendableAnswer {
            releaseSync.await()
            sdkBalance = 1_644uL
        }

        sdkBalance = 1_644uL
        sparkEvents.emit(SdkEvent.PaymentSucceeded(receivedPayment().copy(amount = BigInteger.valueOf(100))))
        runCurrent()
        assertEquals(1, reads)
        sut.restoreExitBackup(SparkExitBackupV1(createdAt = 1, network = "regtest", exitState = "duplicate"), 0)
            .getOrThrow()
        firstRead.complete(Unit)
        runCurrent()
        assertEquals(2, reads)
        verify(sparkService, never()).syncWallet()

        val partial = SparkExitBackupV1(createdAt = 2, network = "regtest", exitState = "partial")
        assertTrue(sut.mergeRemoteExitBackup(partial).isFailure)
        repeatedRead.complete(Unit)
        runCurrent()
        assertEquals(1_544uL, sut.state.value.balanceSats)
        assertFalse(sut.state.value.isBalanceCurrent)

        releaseSync.complete(Unit)
        advanceUntilIdle()
        verify(sparkService).syncWallet()
        assertEquals(1_644uL, sut.state.value.balanceSats)
        assertTrue(sut.state.value.isBalanceCurrent)
    }

    @Test
    fun `a suppressed read finishing after a zero-leaf import refreshes once without updating a wiped wallet`() = test {
        whenever(sparkService.isConnected).thenReturn(true)
        var sdkBalance = 1_544uL
        whenever { sparkService.getInfo() }.thenAnswer { info(sdkBalance) }
        val sut = createSut()
        sut.start(0).getOrThrow()
        clearInvocations(sparkService)

        // Case 1: readState overlaps a 0-leaf import and finishes only after that final import already returned.
        val importEntered = CompletableDeferred<Unit>()
        val releaseImport = CompletableDeferred<Unit>()
        whenever { sparkService.importExitState("duplicate") }.doSuspendableAnswer {
            importEntered.complete(Unit)
            releaseImport.await()
            ImportUnilateralExitStateResponse(0u, 0u, 0u, 0u)
        }
        val readPaused = CompletableDeferred<Unit>()
        val releaseRead = CompletableDeferred<Unit>()
        var pauseNextRead = true
        whenever { sparkService.listUnclaimedDeposits() }.doSuspendableAnswer {
            if (pauseNextRead) {
                pauseNextRead = false
                readPaused.complete(Unit)
                releaseRead.await()
            }
            emptyList()
        }

        val merge = async {
            sut.mergeRemoteExitBackup(SparkExitBackupV1(createdAt = 1, network = "regtest", exitState = "duplicate"))
        }
        importEntered.await()

        sdkBalance = 1_644uL
        val refresh = async { sut.refreshState() }
        readPaused.await()

        releaseImport.complete(Unit)
        merge.await().getOrThrow()

        releaseRead.complete(Unit)
        refresh.await().getOrThrow()
        advanceUntilIdle()

        assertEquals(1_644uL, sut.state.value.balanceSats)
        assertTrue(sut.state.value.isBalanceCurrent)
        verify(sparkService, never()).syncWallet()

        // Case 2: a wiped wallet's suppressed read never refreshes after wipe, while a present wallet whose start
        // overlapped an old 0-leaf import still recovers isBalanceCurrent once that import finishes cleanly.
        val oldImportEntered = CompletableDeferred<Unit>()
        val releaseOldImport = CompletableDeferred<Unit>()
        whenever { sparkService.importExitState("old-wallet") }.doSuspendableAnswer {
            oldImportEntered.complete(Unit)
            releaseOldImport.await()
            ImportUnilateralExitStateResponse(0u, 0u, 0u, 0u)
        }
        val oldMerge = async {
            sut.mergeRemoteExitBackup(SparkExitBackupV1(createdAt = 2, network = "regtest", exitState = "old-wallet"))
        }
        oldImportEntered.await()
        sdkBalance = 1_744uL
        sut.refreshState().getOrThrow()
        assertEquals(1_644uL, sut.state.value.balanceSats)

        connectionRecovery.withIdentityChange { sut.wipe(0).getOrThrow() }
        clearInvocations(sparkService)
        releaseOldImport.complete(Unit)
        oldMerge.await().getOrThrow()
        advanceUntilIdle()
        // Wiped wallet's old suppressed read never refreshes.
        verify(sparkService, never()).getInfo()

        // Case 3: if a new wallet's own start overlaps a lingering old 0-leaf import, the new wallet recovers once
        // the old import completes cleanly.
        val old2Entered = CompletableDeferred<Unit>()
        val releaseOld2 = CompletableDeferred<Unit>()
        whenever { sparkService.importExitState("old-wallet-2") }.doSuspendableAnswer {
            old2Entered.complete(Unit)
            releaseOld2.await()
            ImportUnilateralExitStateResponse(0u, 0u, 0u, 0u)
        }
        sut.start(0).getOrThrow()
        val oldMerge2 = async {
            sut.mergeRemoteExitBackup(SparkExitBackupV1(createdAt = 3, network = "regtest", exitState = "old-wallet-2"))
        }
        old2Entered.await()
        connectionRecovery.withIdentityChange { sut.wipe(0).getOrThrow() }
        sdkBalance = 500uL
        sut.start(0).getOrThrow()
        assertEquals(500uL, sut.state.value.balanceSats)
        assertFalse(sut.state.value.isBalanceCurrent)

        releaseOld2.complete(Unit)
        oldMerge2.await().getOrThrow()
        advanceUntilIdle()
        assertEquals(500uL, sut.state.value.balanceSats)
        assertTrue(sut.state.value.isBalanceCurrent)
    }

    @Test
    fun `reconciliation defers when a spend runs during the persisted optimization check before sync`() = test {
        whenever(sparkService.isConnected).thenReturn(true)
        whenever { sparkService.getInfo() }.thenReturn(info(1_544uL))
        whenever { sparkService.importExitState("stored") }
            .thenReturn(ImportUnilateralExitStateResponse(14u, 0u, 0u, 0u))
        whenever { sparkService.prepareSend(any(), anyOrNull(), anyOrNull()) }
            .thenReturn(withdrawal(expiresAt = now.epochSeconds.toULong() + 600uL, amountSats = 200))
        whenever { sparkService.send(any(), anyOrNull()) }
            .thenReturn(sentPayment(fees = 0).copy(amount = BigInteger.valueOf(200)))

        val backing = InMemoryDataStore(AppCacheData())
        val optReads = AtomicInteger(0)
        var triggerSpend = false
        lateinit var sut: SparkRepo
        val store = CacheStore(
            object : DataStore<AppCacheData> by backing {
                override val data = flow {
                    if (triggerSpend && optReads.incrementAndGet() == 2) {
                        triggerSpend = false
                        // A spend starts and finishes while the second persisted-optimization check is suspended.
                        sut.withdrawAll(ADDRESS, confirmedFeeSats = 500uL).getOrThrow()
                    }
                    emit(backing.data.first())
                }
            },
            clock,
        )
        sut = createSut(store)
        sut.start(0).getOrThrow()
        advanceUntilIdle()
        clearInvocations(sparkService)

        triggerSpend = true
        val result = sut.mergeRemoteExitBackup(
            SparkExitBackupV1(createdAt = 1, network = "regtest", exitState = "stored"),
        )

        assertIs<SparkExitBackupDeferred>(result.exceptionOrNull())
        verify(sparkService, never()).syncWallet()
    }

    @Test
    fun `thrown cancelled or partial-write failed import never triggers automatic refresh`() = test {
        whenever(sparkService.isConnected).thenReturn(true)
        var sdkBalance = 1_544uL
        whenever { sparkService.getInfo() }.thenAnswer { info(sdkBalance) }
        val sut = createSut()
        sut.start(0).getOrThrow()
        assertEquals(1_544uL, sut.state.value.balanceSats)
        assertTrue(sut.state.value.isBalanceCurrent)

        // Case 1: import changes SDK balance (simulated partial write) and throws while read finishes during import.
        val import1Entered = CompletableDeferred<Unit>()
        val releaseImport1 = CompletableDeferred<Unit>()
        whenever { sparkService.importExitState("partial-throw") }.doSuspendableAnswer {
            sdkBalance = 3_407uL
            import1Entered.complete(Unit)
            releaseImport1.await()
            throw SdkException.Generic("chain write failed")
        }
        val merge1 = async {
            sut.mergeRemoteExitBackup(
                SparkExitBackupV1(createdAt = 1, network = "regtest", exitState = "partial-throw"),
            )
        }
        import1Entered.await()
        sut.refreshState().getOrThrow()
        assertEquals(1_544uL, sut.state.value.balanceSats)
        assertFalse(sut.state.value.isBalanceCurrent)
        clearInvocations(sparkService)

        releaseImport1.complete(Unit)
        assertTrue(merge1.await().isFailure)
        advanceUntilIdle()
        assertEquals(1_544uL, sut.state.value.balanceSats)
        assertFalse(sut.state.value.isBalanceCurrent)
        verify(sparkService, never()).getInfo()

        // Case 2: import is cancelled after partial balance change and a capped read finishes just after cancellation.
        sdkBalance = 1_544uL
        val sut2 = createSut()
        sut2.start(0).getOrThrow()
        val import2Entered = CompletableDeferred<Unit>()
        whenever { sparkService.importExitState("partial-cancel") }.doSuspendableAnswer {
            sdkBalance = 3_407uL
            import2Entered.complete(Unit)
            awaitCancellation()
        }
        val readPaused = CompletableDeferred<Unit>()
        val releaseRead = CompletableDeferred<Unit>()
        var pauseNextRead = true
        whenever { sparkService.listUnclaimedDeposits() }.doSuspendableAnswer {
            if (pauseNextRead) {
                pauseNextRead = false
                readPaused.complete(Unit)
                releaseRead.await()
            }
            emptyList()
        }
        val merge2 = launch {
            sut2.mergeRemoteExitBackup(
                SparkExitBackupV1(createdAt = 2, network = "regtest", exitState = "partial-cancel"),
            )
        }
        import2Entered.await()
        val lateRefresh = async { sut2.refreshState() }
        readPaused.await()

        merge2.cancel()
        merge2.join()
        clearInvocations(sparkService)

        releaseRead.complete(Unit)
        lateRefresh.await().getOrThrow()
        advanceUntilIdle()

        assertEquals(1_544uL, sut2.state.value.balanceSats)
        assertFalse(sut2.state.value.isBalanceCurrent)
        // Only the already in-flight read's trailing infoAfter call ran; no automatic follow-up refresh started.
        verify(sparkService, times(1)).getInfo()
        verify(sparkService, never()).syncWallet()

        // Case 3: clean 0-leaf import A queues catch-up refresh, then import B partially writes and fails before
        // the delayed catch-up acquires refreshMutex -> catch-up must drop without publishing B's balance.
        sdkBalance = 1_544uL
        val sut3 = createSut()
        sut3.start(0).getOrThrow()
        val importAEntered = CompletableDeferred<Unit>()
        val releaseImportA = CompletableDeferred<Unit>()
        whenever { sparkService.importExitState("clean-zero-a") }.doSuspendableAnswer {
            importAEntered.complete(Unit)
            releaseImportA.await()
            ImportUnilateralExitStateResponse(0u, 0u, 0u, 0u)
        }
        whenever { sparkService.importExitState("failed-partial-b") }.doSuspendableAnswer {
            sdkBalance = 3_407uL
            throw SdkException.Generic("second import failed")
        }
        val blockerEntered = CompletableDeferred<Unit>()
        val releaseBlocker = CompletableDeferred<Unit>()
        var blockNextRead = false
        whenever { sparkService.listUnclaimedDeposits() }.doSuspendableAnswer {
            if (blockNextRead) {
                blockNextRead = false
                blockerEntered.complete(Unit)
                releaseBlocker.await()
            }
            emptyList()
        }

        val mergeA = async {
            sut3.mergeRemoteExitBackup(
                SparkExitBackupV1(createdAt = 3, network = "regtest", exitState = "clean-zero-a"),
            )
        }
        importAEntered.await()
        // First suppressed read arms suppressedImportRead; blocker read then holds refreshMutex while A completes.
        sut3.refreshState().getOrThrow()
        blockNextRead = true
        val mutexBlocker = async { sut3.refreshState() }
        blockerEntered.await()

        releaseImportA.complete(Unit)
        mergeA.await().getOrThrow()
        // Run queued coroutines so A's catch-up enters refreshStateIfCleanImport and waits on refreshMutex.
        runCurrent()

        // Import B now mutates SDK balance and fails before A's catch-up acquires refreshMutex.
        assertTrue(
            sut3.mergeRemoteExitBackup(
                SparkExitBackupV1(createdAt = 4, network = "regtest", exitState = "failed-partial-b"),
            ).isFailure,
        )
        clearInvocations(sparkService)

        releaseBlocker.complete(Unit)
        mutexBlocker.await().getOrThrow()
        advanceUntilIdle()

        assertEquals(1_544uL, sut3.state.value.balanceSats)
        assertFalse(sut3.state.value.isBalanceCurrent)
        // Only mutexBlocker's trailing infoAfter ran; A's delayed catch-up dropped under refreshMutex.
        verify(sparkService, times(1)).getInfo()
        verify(sparkService, never()).syncWallet()
    }

    @Test
    fun `concurrent refresh during exit state import never publishes stale overstated balance`() = test {
        whenever(sparkService.isConnected).thenReturn(true)
        var sdkBalance = 1_544uL
        whenever { sparkService.getInfo() }.thenAnswer { info(sdkBalance) }
        val sut = createSut()
        sut.start(0).getOrThrow()
        assertEquals(1_544uL, sut.state.value.balanceSats)

        val importEntered = CompletableDeferred<Unit>()
        val finishImport = CompletableDeferred<Unit>()
        whenever { sparkService.importExitState("stored") }.doSuspendableAnswer {
            sdkBalance = 3_407uL
            importEntered.complete(Unit)
            finishImport.await()
            ImportUnilateralExitStateResponse(14u, 0u, 0u, 0u)
        }
        whenever { sparkService.syncWallet() }.thenAnswer { throw SdkException.Generic("offline") }

        val merge = async {
            sut.mergeRemoteExitBackup(SparkExitBackupV1(createdAt = 1, network = "regtest", exitState = "stored"))
        }
        importEntered.await()

        // A concurrent refresh while importExitState committed leaves must never surface stale 3,407.
        sut.refreshState().getOrThrow()
        assertEquals(1_544uL, sut.state.value.balanceSats)
        assertFalse(sut.state.value.isBalanceCurrent)

        finishImport.complete(Unit)
        assertIs<SparkExitBackupDeferred>(merge.await().exceptionOrNull())
        assertEquals(1_544uL, sut.state.value.balanceSats)
    }

    @Test
    fun `completed send during in-flight reconciliation queues follow-up sync once send leaves flight`() = test {
        whenever(sparkService.isConnected).thenReturn(true)
        whenever { sparkService.exportExitState() }.thenReturn("clean")
        var sdkBalance = 1_544uL
        whenever { sparkService.getInfo() }.thenAnswer { info(sdkBalance) }
        val sut = createSut()
        sut.start(0).getOrThrow()
        clearInvocations(sparkService)

        whenever { sparkService.importExitState("stored") }
            .thenReturn(ImportUnilateralExitStateResponse(14u, 0u, 0u, 0u))
        val firstSyncEntered = CompletableDeferred<Unit>()
        val releaseFirstSync = CompletableDeferred<Unit>()
        var syncCalls = 0
        whenever { sparkService.syncWallet() }.doSuspendableAnswer {
            syncCalls += 1
            if (syncCalls == 1) {
                firstSyncEntered.complete(Unit)
                releaseFirstSync.await()
            } else {
                sdkBalance = 1_344uL
            }
        }
        whenever { sparkService.prepareSend(any(), anyOrNull(), anyOrNull()) }
            .thenReturn(withdrawal(expiresAt = now.epochSeconds.toULong() + 600uL, amountSats = 200))
        val sendFinishing = CompletableDeferred<Unit>()
        whenever { sparkService.send(any(), anyOrNull()) }.doSuspendableAnswer {
            sdkBalance = 3_207uL
            sparkEvents.emit(SdkEvent.PaymentSucceeded(sentPayment(fees = 0).copy(amount = BigInteger.valueOf(200))))
            runCurrent()
            sendFinishing.await()
            sentPayment(fees = 0).copy(amount = BigInteger.valueOf(200))
        }

        val merge = async {
            sut.mergeRemoteExitBackup(SparkExitBackupV1(createdAt = 1, network = "regtest", exitState = "stored"))
        }
        advanceTimeBy(10.milliseconds)
        runCurrent()
        assertTrue(firstSyncEntered.isCompleted)

        val withdrawal = async { sut.withdrawAll(ADDRESS, confirmedFeeSats = 500uL) }
        runCurrent()
        releaseFirstSync.complete(Unit)
        assertIs<SparkExitBackupDeferred>(merge.await().exceptionOrNull())
        assertEquals(1_544uL, sut.state.value.balanceSats)

        sendFinishing.complete(Unit)
        advanceUntilIdle()
        withdrawal.await().getOrThrow()

        assertEquals(2, syncCalls)
        assertEquals(1_344uL, sut.state.value.balanceSats)
        assertEquals("clean", sut.exitBackup().getOrThrow()?.exitState)
    }

    @Test
    fun `queued optimization event after reconciliation re-arms and reconciles once optimization completes`() = test {
        whenever(sparkService.isConnected).thenReturn(true)
        whenever { sparkService.exportExitState() }.thenReturn("clean")
        var sdkBalance = 1_544uL
        whenever { sparkService.getInfo() }.thenAnswer { info(sdkBalance) }
        val sut = createSut()
        sut.start(0).getOrThrow()
        clearInvocations(sparkService)

        whenever { sparkService.importExitState("stored") }
            .thenReturn(ImportUnilateralExitStateResponse(14u, 0u, 0u, 0u))
        var syncCalls = 0
        whenever { sparkService.syncWallet() }.doSuspendableAnswer {
            syncCalls += 1
            if (syncCalls >= 2) sdkBalance = 1_644uL
        }

        sut.mergeRemoteExitBackup(SparkExitBackupV1(createdAt = 1, network = "regtest", exitState = "stored"))
            .getOrThrow()
        assertEquals(1, syncCalls)

        // A queued optimization event draining right after syncWallet returns re-arms reconciliation.
        sparkEvents.emit(SdkEvent.AutoOptimization(AutoOptimizationEvent.Started(1u)))
        runCurrent()
        sdkBalance = 3_407uL
        sut.refreshState().getOrThrow()
        assertEquals(1_544uL, sut.state.value.balanceSats)

        sparkEvents.emit(SdkEvent.AutoOptimization(AutoOptimizationEvent.Completed))
        advanceUntilIdle()

        assertEquals(2, syncCalls)
        assertEquals(1_644uL, sut.state.value.balanceSats)
        assertEquals("clean", sut.exitBackup().getOrThrow()?.exitState)
    }

    @Test
    fun `persisted optimization activity defers reconciliation and wipe clears optimization state`() = test {
        whenever(sparkService.isConnected).thenReturn(true)
        whenever { sparkService.exportExitState() }.thenReturn("clean")
        whenever { sparkService.importExitState("stored") }
            .thenReturn(ImportUnilateralExitStateResponse(5u, 0u, 0u, 0u))
        val sut = createSut()
        sut.start(0).getOrThrow()
        cacheStore.update { it.copy(sparkOptimizationActivityAt = now.toEpochMilliseconds()) }

        assertIs<SparkExitBackupDeferred>(
            sut.mergeRemoteExitBackup(SparkExitBackupV1(createdAt = 1, network = "regtest", exitState = "stored"))
                .exceptionOrNull(),
        )
        assertNull(sut.exitBackup().getOrThrow())

        // Past the 330s reservation grace, reconciliation succeeds.
        now += 331.seconds
        assertEquals("clean", sut.exitBackup().getOrThrow()?.exitState)

        // Wiping during an active optimization resets isOptimizing so the next wallet reconciles cleanly.
        sparkEvents.emit(SdkEvent.AutoOptimization(AutoOptimizationEvent.Started(1u)))
        runCurrent()
        connectionRecovery.withIdentityChange { sut.wipe(0).getOrThrow() }
        cacheStore.update { it.copy(sparkOptimizationActivityAt = null) }
        sut.start(0).getOrThrow()
        sut.mergeRemoteExitBackup(SparkExitBackupV1(createdAt = 2, network = "regtest", exitState = "stored"))
            .getOrThrow()
        assertEquals("clean", sut.exitBackup().getOrThrow()?.exitState)
    }

    @Test
    fun `importing staged exit data returns pending on reconciliation timeout within one bound`() = test {
        whenever { sparkService.importExitState("s") }
            .thenReturn(ImportUnilateralExitStateResponse(3u, 0u, 0u, 0u))
        whenever { sparkService.syncWallet() }.doSuspendableAnswer { awaitCancellation() }
        val sut = createSut()
        sut.restoreExitBackup(SparkExitBackupV1(createdAt = 1, network = "regtest", exitState = "s"), 0).getOrThrow()
        whenever(sparkService.isConnected).thenReturn(true)

        val result = sut.importStagedExitState()

        assertEquals(StagedExitImport.Pending, result)
        assertFalse(File(Env.sparkExitRestorePath(0)).exists())
        verify(sparkService, times(1)).syncWallet()
    }

    @Test
    fun `reconciliation waits for async optimization timestamp clear before running sync`() = test {
        whenever(sparkService.isConnected).thenReturn(true)
        whenever { sparkService.exportExitState() }.thenReturn("clean")
        whenever { sparkService.importExitState("stored") }
            .thenReturn(ImportUnilateralExitStateResponse(5u, 0u, 0u, 0u))
        val clearEntered = CompletableDeferred<Unit>()
        val releaseClear = CompletableDeferred<Unit>()
        whenever { cacheStore.update(any()) }.doSuspendableAnswer {
            val transform = it.getArgument<(AppCacheData) -> AppCacheData>(0)
            val next = transform(cacheData.value)
            if (cacheData.value.sparkOptimizationActivityAt != null && next.sparkOptimizationActivityAt == null) {
                clearEntered.complete(Unit)
                releaseClear.await()
            }
            cacheData.value = next
        }
        val sut = createSut()
        sut.start(0).getOrThrow()
        clearInvocations(sparkService)

        sparkEvents.emit(SdkEvent.AutoOptimization(AutoOptimizationEvent.Started(1u)))
        runCurrent()

        val merge = async {
            sut.mergeRemoteExitBackup(SparkExitBackupV1(createdAt = 1, network = "regtest", exitState = "stored"))
        }
        runCurrent()
        assertFalse(merge.isCompleted)

        val completedEvent = launch { sparkEvents.emit(SdkEvent.AutoOptimization(AutoOptimizationEvent.Completed)) }
        runCurrent()
        assertTrue(clearEntered.isCompleted)
        // Before DataStore commits null, isOptimizing must stay true so reconciliation does not spuriously defer.
        assertFalse(merge.isCompleted)
        verify(sparkService, never()).syncWallet()

        releaseClear.complete(Unit)
        completedEvent.join()
        advanceUntilIdle()

        assertTrue(merge.await().isSuccess)
        verify(sparkService, times(1)).syncWallet()
        assertEquals("clean", sut.exitBackup().getOrThrow()?.exitState)
    }

    @Test
    fun `completed send while unreconciled triggers reconciliation after leaving flight and updates balance`() = test {
        whenever(sparkService.isConnected).thenReturn(true)
        whenever { sparkService.exportExitState() }.thenReturn("clean")
        var sdkBalance = 1_544uL
        whenever { sparkService.getInfo() }.thenAnswer { info(sdkBalance) }
        val sut = createSut()
        sut.start(0).getOrThrow()
        assertEquals(1_544uL, sut.state.value.balanceSats)
        clearInvocations(sparkService)

        whenever { sparkService.importExitState("stored") }
            .thenReturn(ImportUnilateralExitStateResponse(14u, 0u, 0u, 0u))
        var failSync = true
        val syncStarted = CompletableDeferred<Unit>()
        whenever { sparkService.syncWallet() }.doSuspendableAnswer {
            if (failSync) throw SdkException.Generic("offline")
            syncStarted.complete(Unit)
            sdkBalance = 1_344uL
        }
        assertIs<SparkExitBackupDeferred>(
            sut.mergeRemoteExitBackup(SparkExitBackupV1(createdAt = 1, network = "regtest", exitState = "stored"))
                .exceptionOrNull(),
        )
        val generationBefore = sut.exitStateGeneration.value

        // Send completes while operators recover; SDK still reports stale 3,207 until reconciliation runs after send.
        failSync = false
        val sendFinishing = CompletableDeferred<Unit>()
        whenever { sparkService.prepareSend(any(), anyOrNull(), anyOrNull()) }
            .thenReturn(withdrawal(expiresAt = now.epochSeconds.toULong() + 600uL, amountSats = 200))
        whenever { sparkService.send(any(), anyOrNull()) }.doSuspendableAnswer {
            sdkBalance = 3_207uL
            sparkEvents.emit(SdkEvent.PaymentSucceeded(sentPayment(fees = 0).copy(amount = BigInteger.valueOf(200))))
            runCurrent()
            sendFinishing.await()
            sentPayment(fees = 0).copy(amount = BigInteger.valueOf(200))
        }

        val withdrawal = async { sut.withdrawAll(ADDRESS, confirmedFeeSats = 500uL) }
        runCurrent()
        // While send is still in flight, reconciliation waits and stale 3,207 is never shown.
        assertEquals(1_544uL, sut.state.value.balanceSats)
        assertFalse(syncStarted.isCompleted)

        // Once send leaves flight, background reconciliation syncs, updates balance to 1,344, and signals exit backup.
        sendFinishing.complete(Unit)
        advanceUntilIdle()
        withdrawal.await().getOrThrow()

        assertTrue(syncStarted.isCompleted)
        assertEquals(1_344uL, sut.state.value.balanceSats)
        assertTrue(sut.exitStateGeneration.value > generationBefore)
        assertEquals("clean", sut.exitBackup().getOrThrow()?.exitState)
    }

    @Test
    fun `staged exit data spark fails to import for another reason stays pending`() = test {
        whenever { sparkService.importExitState(any()) }.thenAnswer { throw SdkException.Generic("offline") }
        val sut = createSut()
        sut.restoreExitBackup(SparkExitBackupV1(createdAt = 1, network = "regtest", exitState = "s"), 0)

        assertEquals(StagedExitImport.Pending, sut.importStagedExitState())
        whenever(sparkService.isConnected).thenReturn(true)
        assertEquals(StagedExitImport.Pending, sut.importStagedExitState())
        assertTrue(File(Env.sparkExitRestorePath(0)).exists())
    }

    @Test
    fun `failed partial exit import keeps later ordinary and post-payment reads capped until reconciled`() = test {
        whenever(sparkService.isConnected).thenReturn(true)
        whenever { sparkService.exportExitState() }.thenReturn("clean")
        var sdkBalance = 1_544uL
        whenever { sparkService.getInfo() }.thenAnswer { info(sdkBalance) }
        val sut = createSut()
        sut.start(0).getOrThrow()
        assertEquals(1_544uL, sut.state.value.balanceSats)
        assertTrue(sut.state.value.isBalanceCurrent)
        clearInvocations(sparkService)

        whenever { sparkService.importExitState("partial-throw") }.doSuspendableAnswer {
            sdkBalance = 3_407uL
            throw SdkException.Generic("chain write failed")
        }
        var failSync = true
        val syncStarted = CompletableDeferred<Unit>()
        whenever { sparkService.syncWallet() }.doSuspendableAnswer {
            if (failSync) throw SdkException.Generic("offline")
            syncStarted.complete(Unit)
            sdkBalance = 1_344uL
        }

        assertTrue(
            sut.mergeRemoteExitBackup(
                SparkExitBackupV1(createdAt = 1, network = "regtest", exitState = "partial-throw"),
            ).isFailure,
        )
        assertFalse(sut.hasMergedRemoteExitState)

        // A later ordinary read after the failed import must not leak the overstated partial-import balance.
        sut.refreshState().getOrThrow()
        assertEquals(1_544uL, sut.state.value.balanceSats)
        assertFalse(sut.state.value.isBalanceCurrent)
        assertNull(sut.exitBackup().getOrThrow())

        // A later payment whose post-payment read sees stale 3,207 must keep Spending capped until sync reconciles it.
        val generationBefore = sut.exitStateGeneration.value
        failSync = false
        val sendFinishing = CompletableDeferred<Unit>()
        whenever { sparkService.prepareSend(any(), anyOrNull(), anyOrNull()) }
            .thenReturn(withdrawal(expiresAt = now.epochSeconds.toULong() + 600uL, amountSats = 200))
        whenever { sparkService.send(any(), anyOrNull()) }.doSuspendableAnswer {
            sdkBalance = 3_207uL
            sparkEvents.emit(SdkEvent.PaymentSucceeded(sentPayment(fees = 0).copy(amount = BigInteger.valueOf(200))))
            runCurrent()
            sendFinishing.await()
            sentPayment(fees = 0).copy(amount = BigInteger.valueOf(200))
        }

        val withdrawal = async { sut.withdrawAll(ADDRESS, confirmedFeeSats = 500uL) }
        runCurrent()
        assertEquals(1_544uL, sut.state.value.balanceSats)
        assertFalse(syncStarted.isCompleted)

        sendFinishing.complete(Unit)
        advanceUntilIdle()
        withdrawal.await().getOrThrow()

        assertTrue(syncStarted.isCompleted)
        assertEquals(1_344uL, sut.state.value.balanceSats)
        assertTrue(sut.state.value.isBalanceCurrent)
        assertTrue(sut.exitStateGeneration.value > generationBefore)
        assertEquals("clean", sut.exitBackup().getOrThrow()?.exitState)
    }

    @Test
    fun `validation-only invalid input import failure never marks unreconciled or hides fresh balance`() = test {
        whenever(sparkService.isConnected).thenReturn(true)
        whenever { sparkService.exportExitState() }.thenReturn("clean")
        var sdkBalance = 1_544uL
        whenever { sparkService.getInfo() }.thenAnswer { info(sdkBalance) }
        val sut = createSut()
        sut.start(0).getOrThrow()
        assertEquals(1_544uL, sut.state.value.balanceSats)
        assertTrue(sut.state.value.isBalanceCurrent)
        clearInvocations(sparkService)

        // Fresh incoming balance arriving during an in-flight InvalidInput import must surface via clean catch-up.
        val importEntered = CompletableDeferred<Unit>()
        val releaseImport = CompletableDeferred<Unit>()
        whenever { sparkService.importExitState("bad-format") }.doSuspendableAnswer {
            importEntered.complete(Unit)
            releaseImport.await()
            throw SdkException.InvalidInput("unsupported version")
        }
        val merge = async {
            sut.mergeRemoteExitBackup(SparkExitBackupV1(createdAt = 1, network = "regtest", exitState = "bad-format"))
        }
        importEntered.await()
        sdkBalance = 1_644uL
        sut.refreshState().getOrThrow()
        assertEquals(1_544uL, sut.state.value.balanceSats)

        releaseImport.complete(Unit)
        assertIs<SparkError.ExitStateUnimportable>(merge.await().exceptionOrNull())
        advanceUntilIdle()

        assertEquals(1_644uL, sut.state.value.balanceSats)
        assertTrue(sut.state.value.isBalanceCurrent)
        verify(sparkService, never()).syncWallet()

        // Later ordinary read and staged InvalidInput rejection also require no sync and hide no new funds.
        sdkBalance = 1_744uL
        sut.refreshState().getOrThrow()
        assertEquals(1_744uL, sut.state.value.balanceSats)
        assertTrue(sut.state.value.isBalanceCurrent)
        assertEquals("clean", sut.exitBackup().getOrThrow()?.exitState)

        File(Env.sparkExitRestorePath(0)).apply {
            parentFile?.mkdirs()
            writeText("bad-format")
        }
        assertIs<StagedExitImport.Rejected>(sut.importStagedExitState())
        sdkBalance = 1_844uL
        sut.refreshState().getOrThrow()
        assertEquals(1_844uL, sut.state.value.balanceSats)
        assertTrue(sut.state.value.isBalanceCurrent)
        verify(sparkService, never()).syncWallet()
    }

    @Test
    fun `cancelled exit import marks unreconciled for later reads without tainting a wiped wallet`() = test {
        whenever(sparkService.isConnected).thenReturn(true)
        whenever { sparkService.exportExitState() }.thenReturn("clean")
        var sdkBalance = 1_544uL
        whenever { sparkService.getInfo() }.thenAnswer { info(sdkBalance) }
        val sut = createSut()
        sut.start(0).getOrThrow()
        clearInvocations(sparkService)

        val entered = CompletableDeferred<Unit>()
        whenever { sparkService.importExitState("cancel-partial") }.doSuspendableAnswer {
            sdkBalance = 3_407uL
            entered.complete(Unit)
            awaitCancellation()
        }
        var failSync = true
        whenever { sparkService.syncWallet() }.doSuspendableAnswer {
            if (failSync) throw SdkException.Generic("offline")
            sdkBalance = 1_544uL
        }

        val job = launch {
            sut.mergeRemoteExitBackup(
                SparkExitBackupV1(createdAt = 1, network = "regtest", exitState = "cancel-partial"),
            )
        }
        entered.await()
        job.cancel()
        job.join()
        assertFalse(sut.hasMergedRemoteExitState)

        // Subsequent ordinary read stays capped until reconciliation succeeds.
        sut.refreshState().getOrThrow()
        assertEquals(1_544uL, sut.state.value.balanceSats)
        assertFalse(sut.state.value.isBalanceCurrent)
        assertNull(sut.exitBackup().getOrThrow())

        // A retry returning 0 leaves after a prior failed partial import must still trigger reconciliation.
        whenever { sparkService.importExitState("retry-zero") }
            .thenReturn(ImportUnilateralExitStateResponse(0u, 0u, 0u, 0u))
        assertIs<SparkExitBackupDeferred>(
            sut.mergeRemoteExitBackup(
                SparkExitBackupV1(createdAt = 1, network = "regtest", exitState = "retry-zero"),
            ).exceptionOrNull(),
        )
        assertNull(sut.exitBackup().getOrThrow())

        failSync = false
        assertEquals("clean", sut.exitBackup().getOrThrow()?.exitState)
        assertEquals(1_544uL, sut.state.value.balanceSats)
        assertTrue(sut.state.value.isBalanceCurrent)

        // A cancelled import belonging to an old wiped wallet generation must never taint the new wallet.
        val wipeEntered = CompletableDeferred<Unit>()
        whenever { sparkService.importExitState("cancel-before-wipe") }.doSuspendableAnswer {
            wipeEntered.complete(Unit)
            awaitCancellation()
        }
        val oldJob = launch {
            sut.mergeRemoteExitBackup(
                SparkExitBackupV1(createdAt = 2, network = "regtest", exitState = "cancel-before-wipe"),
            )
        }
        wipeEntered.await()
        connectionRecovery.withIdentityChange { sut.wipe(0).getOrThrow() }
        whenever { sparkService.syncWallet() }.thenReturn(Unit)
        sdkBalance = 2_000uL
        sut.start(0).getOrThrow()
        clearInvocations(sparkService)

        // Cancel the stale job after the new wallet has started while syncWallet would fail if invoked.
        whenever { sparkService.syncWallet() }.thenAnswer { throw SdkException.Generic("offline") }
        oldJob.cancel()
        oldJob.join()

        sdkBalance = 2_500uL
        sut.refreshState().getOrThrow()
        assertEquals(2_500uL, sut.state.value.balanceSats)
        assertTrue(sut.state.value.isBalanceCurrent)
        assertEquals("clean", sut.exitBackup().getOrThrow()?.exitState)
        verify(sparkService, never()).syncWallet()
    }

    @Test
    fun `synced event clears failed exit import guard only when clean and strictly newer than failure`() = test {
        whenever(sparkService.isConnected).thenReturn(true)
        whenever { sparkService.exportExitState() }.thenReturn("clean")
        var sdkBalance = 1_544uL
        var syncError: SyncError? = null
        whenever { sparkService.getInfo() }.thenAnswer {
            info(sdkBalance).copy(lastSyncedAt = now.epochSeconds.toULong(), lastSyncError = syncError)
        }
        val sut = createSut()
        sut.start(0).getOrThrow()
        clearInvocations(sparkService)

        whenever { sparkService.importExitState("partial-throw") }.doSuspendableAnswer {
            sdkBalance = 3_407uL
            throw SdkException.Generic("transient")
        }
        whenever { sparkService.syncWallet() }.thenAnswer { throw SdkException.Generic("offline") }
        assertTrue(
            sut.mergeRemoteExitBackup(
                SparkExitBackupV1(createdAt = 1, network = "regtest", exitState = "partial-throw"),
            ).isFailure,
        )
        val genBefore = sut.exitStateGeneration.value

        // Stale Synced (same second as failure) must not clear the guard.
        sparkEvents.emit(SdkEvent.Synced)
        advanceUntilIdle()
        assertEquals(1_544uL, sut.state.value.balanceSats)
        assertFalse(sut.state.value.isBalanceCurrent)
        assertEquals(genBefore, sut.exitStateGeneration.value)
        assertNull(sut.exitBackup().getOrThrow())

        // Newer Synced with lastSyncError present must also not clear the guard.
        now += 30.seconds
        syncError = SyncError.Network("operator timeout")
        sparkEvents.emit(SdkEvent.Synced)
        advanceUntilIdle()
        assertEquals(1_544uL, sut.state.value.balanceSats)
        assertFalse(sut.state.value.isBalanceCurrent)
        assertEquals(genBefore, sut.exitStateGeneration.value)

        // Newer clean Synced reconciles the failed import, surfaces true balance, and unblocks export.
        now += 30.seconds
        syncError = null
        sdkBalance = 1_644uL
        sparkEvents.emit(SdkEvent.Synced)
        advanceUntilIdle()
        assertEquals(1_644uL, sut.state.value.balanceSats)
        assertTrue(sut.state.value.isBalanceCurrent)
        assertTrue(sut.exitStateGeneration.value > genBefore)
        assertEquals("clean", sut.exitBackup().getOrThrow()?.exitState)
    }

    // Same-process start reconnect coverage: unreconciledExitImport is volatile in-memory so cold process death starts
    // fresh (preserving usable offline restored balances while online cold start still runs syncAfterConnecting first).
    @Test
    fun `same-process start reconciles failed exit import when online and keeps guard when offline`() = test {
        whenever(sparkService.isConnected).thenReturn(true)
        whenever { sparkService.exportExitState() }.thenReturn("clean")
        var sdkBalance = 1_544uL
        whenever { sparkService.getInfo() }.thenAnswer { info(sdkBalance) }
        val sut = createSut()
        sut.start(0).getOrThrow()
        clearInvocations(sparkService)

        whenever { sparkService.importExitState("partial-throw") }.doSuspendableAnswer {
            sdkBalance = 3_407uL
            throw SdkException.Generic("transient")
        }
        var failSync = true
        whenever { sparkService.syncWallet() }.doSuspendableAnswer {
            if (failSync) throw SdkException.Generic("offline")
            sdkBalance = 1_644uL
        }
        assertTrue(
            sut.mergeRemoteExitBackup(
                SparkExitBackupV1(createdAt = 1, network = "regtest", exitState = "partial-throw"),
            ).isFailure,
        )

        // Offline foreground restart keeps guard active and refuses overstated balance & export.
        whenever { sparkService.connect(any(), any()) }.thenReturn(false)
        sut.start(0).getOrThrow()
        advanceUntilIdle()
        assertEquals(1_544uL, sut.state.value.balanceSats)
        assertFalse(sut.state.value.isBalanceCurrent)
        assertNull(sut.exitBackup().getOrThrow())

        // Online foreground restart runs syncAfterConnecting, reconciles, and surfaces the true fresh balance.
        val genBefore = sut.exitStateGeneration.value
        failSync = false
        sut.start(0).getOrThrow()
        advanceUntilIdle()
        assertEquals(1_644uL, sut.state.value.balanceSats)
        assertTrue(sut.state.value.isBalanceCurrent)
        assertTrue(sut.exitStateGeneration.value > genBefore)
        assertEquals("clean", sut.exitBackup().getOrThrow()?.exitState)
    }

    @Test
    fun `fresh incoming payment and claimed deposit after failed exit import reconcile and show new funds`() = test {
        whenever(sparkService.isConnected).thenReturn(true)
        whenever { sparkService.exportExitState() }.thenReturn("clean")
        var sdkBalance = 1_544uL
        whenever { sparkService.getInfo() }.thenAnswer { info(sdkBalance) }
        val sut = createSut()
        sut.start(0).getOrThrow()
        val events = mutableListOf<Event>()
        val collectJob = backgroundScope.launch { sut.nodeEvents.collect { events += it } }
        runCurrent()
        clearInvocations(sparkService)

        // 1. Transient non-InvalidInput failure with 0 leaves written: incoming receive must NOT stay silently hidden.
        whenever { sparkService.importExitState("zero-leaf-transient") }.doSuspendableAnswer {
            throw SdkException.Generic("transient")
        }
        whenever { sparkService.syncWallet() }.doSuspendableAnswer {
            // Sync confirms no stale leaves; actual balance is 1_644.
            sdkBalance = 1_644uL
        }
        assertTrue(
            sut.mergeRemoteExitBackup(
                SparkExitBackupV1(createdAt = 1, network = "regtest", exitState = "zero-leaf-transient"),
            ).isFailure,
        )
        sdkBalance = 1_644uL
        sparkEvents.emit(SdkEvent.PaymentSucceeded(receivedPayment()))
        advanceUntilIdle()

        assertEquals(1_644uL, sut.state.value.balanceSats)
        assertTrue(sut.state.value.isBalanceCurrent)
        assertEquals(1, events.count { it is Event.PaymentReceived })
        assertEquals("clean", sut.exitBackup().getOrThrow()?.exitState)

        // 2. Partial-write failure followed by incoming receive: never leaks inflated 3,507, reconciles to 1,744.
        whenever { sparkService.importExitState("partial-then-receive") }.doSuspendableAnswer {
            sdkBalance = 3_407uL
            throw SdkException.Generic("partial write")
        }
        val syncGate = CompletableDeferred<Unit>()
        whenever { sparkService.syncWallet() }.doSuspendableAnswer {
            syncGate.await()
            sdkBalance = 1_744uL
        }
        assertTrue(
            sut.mergeRemoteExitBackup(
                SparkExitBackupV1(createdAt = 2, network = "regtest", exitState = "partial-then-receive"),
            ).isFailure,
        )
        sdkBalance = 3_507uL
        sparkEvents.emit(
            SdkEvent.PaymentSucceeded(receivedPayment().copy(id = "receive-2", amount = BigInteger.valueOf(100))),
        )
        runCurrent()
        assertEquals(1_644uL, sut.state.value.balanceSats)
        assertFalse(sut.state.value.isBalanceCurrent)

        syncGate.complete(Unit)
        advanceUntilIdle()
        assertEquals(1_744uL, sut.state.value.balanceSats)
        assertTrue(sut.state.value.isBalanceCurrent)
        assertEquals(2, events.count { it is Event.PaymentReceived })

        // 3. Claimed on-chain deposit after failed import also triggers sync and surfaces the fresh deposit balance.
        whenever { sparkService.importExitState("failed-before-deposit") }.doSuspendableAnswer {
            throw SdkException.Generic("transient")
        }
        whenever { sparkService.syncWallet() }.doSuspendableAnswer { sdkBalance = 6_744uL }
        assertTrue(
            sut.mergeRemoteExitBackup(
                SparkExitBackupV1(createdAt = 3, network = "regtest", exitState = "failed-before-deposit"),
            ).isFailure,
        )
        sdkBalance = 6_744uL
        sparkEvents.emit(SdkEvent.ClaimedDeposits(emptyList()))
        advanceUntilIdle()
        assertEquals(6_744uL, sut.state.value.balanceSats)
        assertTrue(sut.state.value.isBalanceCurrent)
        collectJob.cancel()
    }

    @Test
    fun `completed payment during in-flight failed exit import reconciles once after failure and stops at wipe`() =
        test {
            whenever(sparkService.isConnected).thenReturn(true)
            whenever { sparkService.exportExitState() }.thenReturn("clean")
            var sdkBalance = 1_544uL
            whenever { sparkService.getInfo() }.thenAnswer { info(sdkBalance) }
            val sut = createSut()
            sut.start(0).getOrThrow()
            val events = mutableListOf<Event>()
            val collectJob = backgroundScope.launch { sut.nodeEvents.collect { events += it } }
            runCurrent()
            clearInvocations(sparkService)

            // 1. Incoming completed payment arrives DURING an in-flight exit import that writes stale leaves then
            // throws.
            val importGate = CompletableDeferred<Unit>()
            whenever { sparkService.importExitState("overlap-throw") }.doSuspendableAnswer {
                sdkBalance = 3_407uL
                importGate.await()
                throw SdkException.Generic("partial write")
            }
            val syncGate = CompletableDeferred<Unit>()
            whenever { sparkService.syncWallet() }.doSuspendableAnswer {
                syncGate.await()
                sdkBalance = 1_644uL
            }
            val mergeJob = async {
                sut.mergeRemoteExitBackup(
                    SparkExitBackupV1(createdAt = 1, network = "regtest", exitState = "overlap-throw"),
                )
            }
            runCurrent()

            // Payment succeeds while import is still in flight: receipt event emits once, stale 3,507 never leaks.
            sdkBalance = 3_507uL
            sparkEvents.emit(SdkEvent.PaymentSucceeded(receivedPayment()))
            runCurrent()
            assertEquals(1, events.count { it is Event.PaymentReceived })
            assertEquals(1_544uL, sut.state.value.balanceSats)
            assertFalse(sut.state.value.isBalanceCurrent)
            verify(sparkService, never()).syncWallet()

            // Import throws: one reconciliation runs after failure without leaking inflated leaves, surfacing 1,644.
            importGate.complete(Unit)
            runCurrent()
            assertTrue(mergeJob.await().isFailure)
            assertEquals(1_544uL, sut.state.value.balanceSats)
            assertFalse(sut.state.value.isBalanceCurrent)

            syncGate.complete(Unit)
            advanceUntilIdle()
            verify(sparkService, times(1)).syncWallet()
            assertEquals(1_644uL, sut.state.value.balanceSats)
            assertTrue(sut.state.value.isBalanceCurrent)
            assertEquals("clean", sut.exitBackup().getOrThrow()?.exitState)
            assertEquals(1, events.count { it is Event.PaymentReceived })

            // 2. Wallet wipe / identity change drops any pending overlapped reconciliation without affecting next
            // wallet.
            clearInvocations(sparkService)
            val wipeImportGate = CompletableDeferred<Unit>()
            whenever { sparkService.importExitState("overlap-wipe") }.doSuspendableAnswer {
                sdkBalance = 4_999uL
                wipeImportGate.await()
                throw SdkException.Generic("stale wallet failure")
            }
            val wipedMergeJob = async {
                sut.mergeRemoteExitBackup(
                    SparkExitBackupV1(createdAt = 2, network = "regtest", exitState = "overlap-wipe"),
                )
            }
            runCurrent()
            sdkBalance = 5_099uL
            val wipedReceive = receivedPayment().copy(id = "receive-wipe", amount = BigInteger.valueOf(100))
            sparkEvents.emit(SdkEvent.PaymentSucceeded(wipedReceive))
            runCurrent()

            connectionRecovery.withIdentityChange { sut.wipe(0).getOrThrow() }
            wipeImportGate.complete(Unit)
            assertTrue(wipedMergeJob.await().isFailure)
            advanceUntilIdle()
            verify(sparkService, never()).syncWallet()
            assertEquals(0uL, sut.state.value.balanceSats)
            collectJob.cancel()
        }

    @Test
    fun `claimed deposit sync during in-flight failed exit import reconciles once after failure and stops at wipe`() =
        test {
            whenever(sparkService.isConnected).thenReturn(true)
            whenever { sparkService.exportExitState() }.thenReturn("clean")
            var sdkBalance = 1_544uL
            whenever { sparkService.getInfo() }.thenAnswer { info(sdkBalance) }
            val sut = createSut()
            sut.start(0).getOrThrow()
            runCurrent()
            clearInvocations(sparkService)

            // 1. ClaimedDeposits sync completes DURING an in-flight import that wrote stale leaves, then import fails.
            val importGate = CompletableDeferred<Unit>()
            whenever { sparkService.importExitState("claim-overlap-throw") }.doSuspendableAnswer {
                sdkBalance = 3_407uL
                importGate.await()
                throw SdkException.Generic("partial write")
            }
            var syncCalls = 0
            val postFailureSyncGate = CompletableDeferred<Unit>()
            whenever { sparkService.syncWallet() }.doSuspendableAnswer {
                syncCalls++
                if (syncCalls == 1) {
                    // Claim sync runs while import is still blocked: balance includes stale leaves + 5,000 claim.
                    sdkBalance = 8_407uL
                } else {
                    postFailureSyncGate.await()
                    // Post-failure reconciliation prunes stale leaves and reveals exact 1,544 + 5,000 = 6,544.
                    sdkBalance = 6_544uL
                }
            }
            val mergeJob = async {
                sut.mergeRemoteExitBackup(
                    SparkExitBackupV1(createdAt = 1, network = "regtest", exitState = "claim-overlap-throw"),
                )
            }
            runCurrent()

            // Emit ClaimedDeposits while importGate stays blocked; claim sync finishes capped without leaking 8,407.
            sparkEvents.emit(SdkEvent.ClaimedDeposits(emptyList()))
            runCurrent()
            assertEquals(1, syncCalls)
            assertEquals(1_544uL, sut.state.value.balanceSats)
            assertFalse(sut.state.value.isBalanceCurrent)

            // Fail import with NO other independent event: drain triggers one post-failure reconciliation.
            importGate.complete(Unit)
            runCurrent()
            assertTrue(mergeJob.await().isFailure)
            assertEquals(1_544uL, sut.state.value.balanceSats)
            assertFalse(sut.state.value.isBalanceCurrent)

            postFailureSyncGate.complete(Unit)
            advanceUntilIdle()
            assertEquals(2, syncCalls)
            assertEquals(6_544uL, sut.state.value.balanceSats)
            assertTrue(sut.state.value.isBalanceCurrent)
            assertEquals("clean", sut.exitBackup().getOrThrow()?.exitState)

            // 2. Wallet wipe / removal during blocked import after ClaimedDeposits drops pending reconciliation.
            val wipeImportGate = CompletableDeferred<Unit>()
            whenever { sparkService.importExitState("claim-overlap-wipe") }.doSuspendableAnswer {
                sdkBalance = 9_999uL
                wipeImportGate.await()
                throw SdkException.Generic("stale wallet failure")
            }
            var postWipeSyncCalls = 0
            whenever { sparkService.syncWallet() }.doSuspendableAnswer {
                postWipeSyncCalls++
                sdkBalance = 11_999uL
            }
            val wipedMergeJob = async {
                sut.mergeRemoteExitBackup(
                    SparkExitBackupV1(createdAt = 2, network = "regtest", exitState = "claim-overlap-wipe"),
                )
            }
            runCurrent()
            sparkEvents.emit(SdkEvent.ClaimedDeposits(emptyList()))
            runCurrent()
            assertEquals(1, postWipeSyncCalls)

            connectionRecovery.withIdentityChange { sut.wipe(0).getOrThrow() }
            wipeImportGate.complete(Unit)
            assertTrue(wipedMergeJob.await().isFailure)
            advanceUntilIdle()
            assertEquals(1, postWipeSyncCalls, "Wiped wallet must not trigger post-failure claim reconciliation")
            assertEquals(0uL, sut.state.value.balanceSats)
        }

    @Test
    fun `a withdrawal tells its caller right before spark sends it`() = test {
        val steps = mutableListOf<String>()
        var duringQuote = {}
        whenever(sparkService.isConnected).thenReturn(true)
        whenever { sparkService.getInfo() }.thenReturn(info(10_000uL))
        whenever { sparkService.prepareSend(any(), anyOrNull(), anyOrNull()) }.thenAnswer {
            steps += "quote"
            duringQuote()
            withdrawal(expiresAt = now.epochSeconds.toULong() + 600uL)
        }
        whenever { sparkService.send(any(), anyOrNull()) }.thenAnswer {
            steps += "send"
            sentPayment(fees = 500)
        }
        val sut = createSut()

        sut.withdrawAll(ADDRESS, confirmedFeeSats = 499uL) { steps += "tell" }
        assertEquals(listOf("quote"), steps, "one refused for its fee isn't sent")

        sut.withdrawAll(ADDRESS, confirmedFeeSats = 500uL) { steps += "tell" }.getOrThrow()
        assertEquals(listOf("quote", "tell", "send"), steps)

        steps.clear()
        duringQuote = { sut.holdForExit() }
        assertTrue(sut.withdrawAll(ADDRESS, confirmedFeeSats = 500uL) { steps += "tell" }.isFailure)
        assertEquals(listOf("quote"), steps, "one that an exit overtook isn't sent")
    }

    @Test
    fun `a failed withdrawal keeps the balance shown while spark reads zero`() = test {
        whenever(sparkService.isConnected).thenReturn(true)
        whenever { sparkService.getInfo() }.thenReturn(info(10_000uL))
        whenever { sparkService.prepareSend(any(), anyOrNull(), anyOrNull()) }
            .thenReturn(withdrawal(expiresAt = now.epochSeconds.toULong() + 600uL))
        whenever { sparkService.send(any(), anyOrNull()) }
            .thenAnswer { throw SdkException.Generic("operators unreachable") }
        val sut = createSut()
        sut.refreshState().getOrThrow()

        assertTrue(sut.withdrawAll(ADDRESS, confirmedFeeSats = 500uL).isFailure)
        whenever { sparkService.getInfo() }.thenReturn(info(0uL))
        sut.refreshState().getOrThrow()

        assertEquals(10_000uL, sut.state.value.shownBalanceSats, "the balance read 0 after the failed withdrawal")
        assertEquals(0uL, sut.state.value.sendableSats, "a send was offered from the kept balance")
    }

    @Test
    fun `a zero read after a full withdrawal clears the balance even while spark's sync fails`() = test {
        val staleZero = info(0uL).copy(lastSyncError = SyncError.Network("operators unreachable"))
        var read = info(10_000uL)
        whenever(sparkService.isConnected).thenReturn(true)
        whenever { sparkService.getInfo() }.thenAnswer { read }
        whenever { sparkService.prepareSend(any(), anyOrNull(), anyOrNull()) }
            .thenReturn(withdrawal(expiresAt = now.epochSeconds.toULong() + 600uL))
        whenever { sparkService.send(any(), anyOrNull()) }.thenAnswer {
            read = staleZero
            sentPayment(fees = 500)
        }
        val sut = createSut()
        sut.refreshState().getOrThrow()

        sut.withdrawAll(ADDRESS, confirmedFeeSats = 500uL).getOrThrow()
        sut.refreshState().getOrThrow()

        assertEquals(0uL, sut.state.value.shownBalanceSats, "the withdrawn balance stayed shown")

        // New funds show on a sync after the withdrawal.
        read = info(2_000uL).copy(lastSyncedAt = now.epochSeconds.toULong() + 1uL)
        sut.refreshState().getOrThrow()
        read = staleZero
        sut.refreshState().getOrThrow()
        assertEquals(2_000uL, sut.state.value.shownBalanceSats, "a stale zero after new funds hid them")
    }

    @Test
    fun `a refresh that read the balance before a full withdrawal never brings it back`() = test {
        val staleZero = info(0uL).copy(lastSyncError = SyncError.Network("operators unreachable"))
        var read = info(10_000uL)
        whenever(sparkService.isConnected).thenReturn(true)
        whenever { sparkService.getInfo() }.thenAnswer { read }
        whenever { sparkService.prepareSend(any(), anyOrNull(), anyOrNull()) }
            .thenReturn(withdrawal(expiresAt = now.epochSeconds.toULong() + 600uL))
        whenever { sparkService.send(any(), anyOrNull()) }.thenAnswer {
            read = staleZero
            sentPayment(fees = 500)
        }
        val sut = createSut()
        sut.refreshState().getOrThrow()
        // A refresh reads the old balance, then waits on the network while the withdrawal goes out.
        val deposits = CompletableDeferred<List<DepositInfo>>()
        var depositReads = 0
        whenever { sparkService.listUnclaimedDeposits() }.doSuspendableAnswer {
            if (depositReads++ == 0) deposits.await() else emptyList()
        }
        val olderRefresh = async { sut.refreshState() }
        runCurrent()
        val withdrawal = async { sut.withdrawAll(ADDRESS, confirmedFeeSats = 500uL) }
        runCurrent()
        deposits.complete(emptyList())
        olderRefresh.await().getOrThrow()
        withdrawal.await().getOrThrow()

        assertEquals(0uL, sut.state.value.shownBalanceSats, "the withdrawn balance came back")
    }

    @Test
    fun `a synced read after a failed withdrawal clears the kept balance even when it reads zero`() = test {
        whenever(sparkService.isConnected).thenReturn(true)
        whenever { sparkService.getInfo() }.thenReturn(info(10_000uL))
        whenever { sparkService.prepareSend(any(), anyOrNull(), anyOrNull()) }
            .thenReturn(withdrawal(expiresAt = now.epochSeconds.toULong() + 600uL))
        whenever { sparkService.send(any(), anyOrNull()) }
            .thenAnswer { throw SdkException.Generic("operators unreachable") }
        val sut = createSut()
        sut.refreshState().getOrThrow()
        assertTrue(sut.withdrawAll(ADDRESS, confirmedFeeSats = 500uL).isFailure)

        whenever { sparkService.getInfo() }.thenReturn(info(0uL).copy(lastSyncedAt = now.epochSeconds.toULong() - 60uL))
        sut.refreshState().getOrThrow()
        val kept = sut.state.value.shownBalanceSats
        assertEquals(10_000uL, kept, "a sync from before the failure cleared the kept balance")

        whenever { sparkService.getInfo() }.thenReturn(info(0uL).copy(lastSyncedAt = now.epochSeconds.toULong() + 1uL))
        sut.refreshState().getOrThrow()
        assertEquals(0uL, sut.state.value.shownBalanceSats, "a sync after the failure kept the old balance")
    }

    @Test
    fun `a failed sync keeps the balance shown while spark reads zero`() = test {
        whenever(sparkService.isConnected).thenReturn(true)
        whenever { sparkService.getInfo() }.thenReturn(info(10_000uL))
        val sut = createSut()
        sut.refreshState().getOrThrow()

        val syncFailed = info(0uL).copy(lastSyncError = SyncError.Network("operators unreachable"))
        whenever { sparkService.getInfo() }.thenReturn(syncFailed)
        sut.refreshState().getOrThrow()
        assertEquals(10_000uL, sut.state.value.shownBalanceSats, "the balance read 0 while the sync failed")
        assertEquals(0uL, sut.state.value.sendableSats, "a send was offered from the kept balance")

        whenever { sparkService.getInfo() }.thenReturn(info(0uL))
        sut.refreshState().getOrThrow()
        assertEquals(0uL, sut.state.value.shownBalanceSats)
    }

    @Test
    fun `an emergency exit drops the kept balance so spending does not count it again after the exit`() = test {
        whenever(sparkService.isConnected).thenReturn(true)
        whenever { sparkService.getInfo() }.thenReturn(info(10_000uL))
        val sut = createSut()
        sut.refreshState().getOrThrow()
        val syncFailed = info(0uL).copy(lastSyncError = SyncError.Network("operators unreachable"))
        whenever { sparkService.getInfo() }.thenReturn(syncFailed)
        sut.refreshState().getOrThrow()
        assertEquals(10_000uL, sut.state.value.shownBalanceSats)

        sut.setExiting(true).getOrThrow()
        assertEquals(0uL, sut.state.value.shownBalanceSats, "the exit kept the balance it moves to savings")
        sut.refreshState().getOrThrow()
        assertEquals(0uL, sut.state.value.shownBalanceSats, "a zero read during the exit kept a balance")

        sut.setExiting(false).getOrThrow()
        assertEquals(0uL, sut.state.value.shownSpendingSats, "spending counted the exited balance again")
    }

    private suspend fun keptAfterFailedSync(): SparkRepo {
        whenever(sparkService.isConnected).thenReturn(true)
        whenever { sparkService.getInfo() }.thenReturn(info(10_000uL))
        val sut = createSut()
        sut.refreshState().getOrThrow()
        val syncFailed = info(0uL).copy(lastSyncError = SyncError.Network("operators unreachable"))
        whenever { sparkService.getInfo() }.thenReturn(syncFailed)
        sut.refreshState().getOrThrow()
        assertEquals(10_000uL, sut.state.value.shownBalanceSats)
        return sut
    }

    @Test
    fun `an exit's tick connects spark again after its reconnect failed`() = test {
        whenever(sparkService.isConnected).thenReturn(true)
        whenever { sparkService.getInfo() }.thenReturn(info(10_000uL))
        val sut = createSut()
        sut.refreshState().getOrThrow()
        sut.holdForExit()
        // The exit's reconnect disconnected Spark, then failed to connect it.
        var isConnected = false
        whenever(sparkService.isConnected).thenAnswer { isConnected }
        whenever { sparkService.connect(any(), any()) }
            .thenThrow(RuntimeException("operators unreachable"))
            .thenAnswer {
                isConnected = true
                true
            }
        sut.setExiting(true, reconnect = true)
        assertFalse(sut.state.value.isReady, "Spark read as ready without a connection")
        assertTrue(sut.state.value.hasStartFailed, "the failed reconnect read as connecting")

        sut.reconnectForExit()

        verify(sparkService, times(2)).connect(0, true)
        assertTrue(sut.state.value.isReady, "Spark read as not ready once it connected again")
    }

    @Test
    fun `a refresh of a disconnected spark leaves it not ready`() = test {
        var isConnected = true
        whenever(sparkService.isConnected).thenAnswer { isConnected }
        whenever { sparkService.getInfo() }.thenReturn(info(10_000uL))
        val sut = createSut()
        sut.refreshState().getOrThrow()
        whenever { sparkService.connect(any(), any()) }.thenThrow(RuntimeException("operators unreachable"))
        whenever { sparkService.disconnect() }.thenAnswer { isConnected = false }
        sut.setExiting(false, reconnect = true)
        // A refresh that read the SDK before it was disconnected publishes after the reset.
        whenever(sparkService.isConnected).thenReturn(true, false)

        sut.refreshState().getOrThrow()

        assertFalse(sut.state.value.isReady, "a stale refresh marked Spark ready without a connection")
        assertTrue(sut.state.value.hasReadState, "a lost connection hid the state Spark read")
        assertEquals(10_000uL, sut.state.value.balanceSats)
    }

    @Test
    fun `an exit's tick leaves a connected spark alone`() = test {
        whenever(sparkService.isConnected).thenReturn(true)
        whenever { sparkService.getInfo() }.thenReturn(info(10_000uL))
        val sut = createSut()
        sut.refreshState().getOrThrow()
        whenever(sparkService.isConnected).thenReturn(false)

        sut.reconnectForExit()

        verify(sparkService, never()).connect(any(), any())
    }

    @Test
    fun `starting spark again keeps the hold of an exit about to start, until that fails or runs`() = test {
        val sut = createSut()
        listOf<suspend () -> Unit>(
            { sut.releaseExitHold() },
            { sut.setExiting(true) },
        ).forEach { endHold ->
            sut.holdForExit()
            sut.start(0)
            assertTrue(sut.state.value.isExiting, "coming back to the app let Spark send while an exit starts")

            endHold()
            sut.start(0)
            assertFalse(sut.state.value.isExiting, "the ended hold still blocks Spark")
        }
    }

    @Test
    fun `an exit start that failed before saving keeps the kept balance`() = test {
        val sut = keptAfterFailedSync()

        sut.holdForExit()
        sut.releaseExitHold()
        sut.refreshState().getOrThrow()

        assertEquals(10_000uL, sut.state.value.shownBalanceSats, "the failed start dropped the kept balance")
    }

    @Test
    fun `a cancelled exit keeps the kept balance`() = test {
        val sut = keptAfterFailedSync()

        sut.holdForExit()
        sut.setExiting(true, reconnect = true).getOrThrow()
        sut.releaseExitHold()
        sut.setExiting(false, reconnect = true).getOrThrow()

        assertEquals(10_000uL, sut.state.value.shownBalanceSats, "the cancel dropped the kept balance")
        assertEquals(10_000uL, sut.state.value.shownSpendingSats)
    }

    @Test
    fun `an exit that ended and a wipe forget the kept balance from before the exit`() = test {
        val sut = keptAfterFailedSync()
        sut.holdForExit()
        sut.setExiting(false).getOrThrow()
        sut.wipe(0).getOrThrow()

        // A restored wallet's exit cancelled while Spark reads 0 shows none of the previous wallet's kept balance.
        sut.releaseExitHold()

        assertEquals(0uL, sut.state.value.shownBalanceSats, "the previous wallet's kept balance came back")
    }

    @Test
    fun `a deposit claimed early is listed only as claimed`() = test {
        whenever(sparkService.isConnected).thenReturn(true)
        listDeposit()
        whenever { sparkService.listPayments() }.thenReturn(listOf(depositPayment()))
        val sut = createSut()

        sut.refreshState().getOrThrow()

        val claimed = sut.state.value.deposits.map { it.isClaimed }
        assertEquals(listOf(true), claimed, "the claimed deposit is in progress too")
        assertEquals(0uL, sut.state.value.pendingDepositSats)
    }

    @Test
    fun `a sent withdrawal succeeds even when the refresh after it fails`() = test {
        whenever(sparkService.isConnected).thenReturn(true)
        whenever { sparkService.getInfo() }.thenReturn(info(10_000uL))
        whenever { sparkService.prepareSend(any(), anyOrNull(), anyOrNull()) }
            .thenReturn(withdrawal(expiresAt = now.epochSeconds.toULong() + 600uL))
        whenever { sparkService.send(any(), anyOrNull()) }.thenReturn(sentPayment(fees = 500))
        whenever { sparkService.listPayments() }.thenAnswer { throw SdkException.Generic("offline") }

        assertTrue(createSut().withdrawAll(ADDRESS, confirmedFeeSats = 500uL).isSuccess)
    }

    @Test
    fun `instant says Spark has not seen the deposit when it is never listed`() = test {
        val sut = createSut()

        sut.followDepositClaim("txid", SparkClaimSpeed.Instant, ceilingSats = 500uL)
        advanceUntilIdle()

        assertEquals(SparkDepositClaim.NotSeen, sut.depositClaims.value["txid"])
    }

    @Test
    fun `claim step follows the offer and the ceiling`() {
        val choice = SparkClaimOffer.Choice("txid", 0u, earlyFeeSats = 300uL, 0u, 198uL, 3u)

        assertEquals(SparkClaimStep.KeepLooking, SparkClaimStep.of(null, 500uL))
        assertEquals(SparkClaimStep.ClaimEarly(choice), SparkClaimStep.of(choice, 300uL))
        assertEquals(SparkClaimStep.Ask(choice), SparkClaimStep.of(choice, 299uL))
        assertEquals(
            SparkClaimStep.Unavailable,
            SparkClaimStep.of(SparkClaimOffer.Standard("txid", 0u, 198uL, 3u), 500uL)
        )
        assertEquals(SparkClaimStep.Adding, SparkClaimStep.of(SparkClaimOffer.Automatic("txid", 0u, 250uL, 0u), 500uL))
    }

    @Test
    fun `a receive recorded without its event gets its paykit contact`() = test {
        whenever { contactResolver.contactPublicKeyForPrivateInvoicePaymentHash("hash") }.thenReturn("pubky-contact")
        whenever { sparkService.listPayments() }.thenReturn(listOf(receivedPayment()))
        whenever(sparkService.isConnected).thenReturn(true)

        createSut().start(0).getOrThrow()

        val activity = argumentCaptor<Activity>()
        verify(activityRepo).upsertActivity(activity.capture())
        assertEquals("pubky-contact", (activity.firstValue as Activity.Lightning).v1.contact)
    }

    @Test
    fun `a paykit send recorded after its outcome takes the contact and note kept for it`() = test {
        cacheData.value = AppCacheData(
            paykitPaymentContacts = mapOf("hash" to "pubky-contact"),
            paykitRequestNotes = mapOf("hash" to "a long note"),
        )
        whenever { sparkService.listPayments() }.thenReturn(listOf(sentPayment(fees = 1)))
        whenever(sparkService.isConnected).thenReturn(true)

        createSut().start(0).getOrThrow()

        val activity = argumentCaptor<Activity>()
        verify(activityRepo).upsertActivity(activity.capture())
        val row = (activity.firstValue as Activity.Lightning).v1
        assertEquals("pubky-contact", row.contact)
        assertEquals("a long note", row.message)
    }

    @Test
    fun `a paykit send reported while spark records it gets its contact, unless that was removed`() = test {
        whenever(sparkService.isConnected).thenReturn(true)
        whenever { sparkService.listPayments() }.thenReturn(listOf(sentPayment(fees = 1)))
        // Paykit reports the payment once Spark has read what it writes the row from.
        whenever { activityRepo.upsertActivity(any()) }.thenAnswer {
            cacheData.update { it.copy(paykitPaymentContacts = mapOf("hash" to "pubky-contact")) }
            Result.success(Unit)
        }
        val detached = setOf(scopedActivityId(WalletScope.default, "hash"))
        for ((removed, links) in listOf(emptySet<String>() to 1, detached to 0)) {
            clearInvocations(activityRepo)
            cacheData.value = AppCacheData(detachedActivityContacts = removed)

            createSut().start(0).getOrThrow()

            val activity = argumentCaptor<Activity>()
            verify(activityRepo).upsertActivity(activity.capture())
            assertNull((activity.firstValue as Activity.Lightning).v1.contact)
            verify(activityRepo, times(links)).setContactIfNone("pubky-contact", "hash")
        }
    }

    @Test
    fun `kept paykit contacts are only dropped before spark connects, when it records nothing`() = test {
        whenever { sparkService.runWhileDisconnected(any()) }
            .doSuspendableAnswer { it.getArgument<suspend () -> Unit>(0)() }
        val sut = createSut()

        sut.start(0).getOrThrow()
        inOrder(activityRepo, sparkService) {
            verifyBlocking(activityRepo) { dropSettledPaymentContacts() }
            verifyBlocking(sparkService) { connect(any(), any()) }
        }

        clearInvocations(activityRepo)
        whenever { sparkService.runWhileDisconnected(any()) }.thenReturn(Unit)
        sut.start(0).getOrThrow()
        verify(activityRepo, never()).dropSettledPaymentContacts()
    }

    @Test
    fun `a paykit withdrawal reported while spark records it gets its contact`() = test {
        whenever { sparkService.listPayments() }.thenReturn(listOf(contactWithdrawal()))
        cacheData.value =
            AppCacheData(pendingSparkWithdrawal = PendingSparkWithdrawal("bcrt1qcontact", 20_000uL, null))
        whenever { activityRepo.upsertActivity(any()) }.thenAnswer {
            cacheData.update { it.copy(paykitPaymentContacts = mapOf("withdrawal" to "pubky-contact")) }
            Result.success(Unit)
        }

        journaledSpark()

        verify(activityRepo).setContactIfNone("pubky-contact", "withdrawal")
    }

    @Test
    fun `a paykit send keeps the contact the user set, or none once detached`() = test {
        cacheData.value = AppCacheData(paykitPaymentContacts = mapOf("hash" to "pubky-contact"))
        val stored = storedSend(PaymentState.SUCCEEDED).copy(contact = "other-contact")
        whenever { activityRepo.getActivity(eq("hash"), any()) }
            .thenReturn(Result.success(Activity.Lightning(stored)))
        whenever { sparkService.listPayments() }.thenReturn(listOf(sentPayment(fees = 1)))
        whenever(sparkService.isConnected).thenReturn(true)
        val activity = argumentCaptor<Activity>()

        createSut().start(0).getOrThrow()
        verify(activityRepo).upsertActivity(activity.capture())
        assertEquals("other-contact", (activity.lastValue as Activity.Lightning).v1.contact)

        cacheData.update {
            it.copy(detachedActivityContacts = setOf(scopedActivityId(WalletScope.default, "hash")))
        }
        whenever { activityRepo.getActivity(eq("hash"), any()) }.thenReturn(Result.success(null))
        createSut().start(0).getOrThrow()
        verify(activityRepo, times(2)).upsertActivity(activity.capture())
        assertNull((activity.lastValue as Activity.Lightning).v1.contact)
    }

    @Test
    fun `a receive whose contact the user detached stays without one`() = test {
        cacheData.value = AppCacheData(detachedActivityContacts = setOf(scopedActivityId(WalletScope.default, "hash")))
        whenever { contactResolver.contactPublicKeyForPrivateInvoicePaymentHash("hash") }.thenReturn("pubky-contact")
        whenever { sparkService.listPayments() }.thenReturn(listOf(receivedPayment()))
        whenever(sparkService.isConnected).thenReturn(true)

        createSut().start(0).getOrThrow()

        val activity = argumentCaptor<Activity>()
        verify(activityRepo).upsertActivity(activity.capture())
        assertNull((activity.firstValue as Activity.Lightning).v1.contact)
        verify(contactResolver, never()).contactPublicKeyForPrivateInvoicePaymentHash(any())
    }

    @Test
    fun `lightning send lookup reads spark's payments and waits until spark has synced them`() = test {
        val sut = createSut()
        assertEquals(SparkLightningSend.Unavailable, sut.lightningSend("hash"))

        whenever(sparkService.isConnected).thenReturn(true)
        whenever { sparkService.syncWallet() }.thenAnswer { throw SdkException.Generic("offline") }
        val failed = sentPayment(fees = 0).copy(id = "failed", status = PaymentStatus.FAILED)
        sut.start(0).getOrThrow()
        whenever { sparkService.listPayments() }.thenReturn(listOf(failed, sentPayment(fees = 1)))
        // A restored wallet lists its payments only after its first sync.
        assertEquals(SparkLightningSend.Unavailable, sut.lightningSend("hash"))

        sparkEvents.emit(SdkEvent.Synced)
        assertEquals(SparkLightningSend.Found(PaymentStatus.COMPLETED, "preimage", 1uL), sut.lightningSend("HASH"))
        assertEquals(SparkLightningSend.NotFound, sut.lightningSend("other"))

        whenever { sparkService.listPayments() }.thenAnswer { throw SdkException.Generic("offline") }
        assertEquals(SparkLightningSend.Unavailable, sut.lightningSend("other"))
        // One it listed as paid stays so.
        assertEquals(SparkLightningSend.Found(PaymentStatus.COMPLETED, "preimage", 1uL), sut.lightningSend("hash"))
    }

    @Test
    fun `a send spark refuses before it leaves is a typed refusal`() = test {
        whenever(sparkService.getInfo()).thenReturn(info(10_000uL))
        val sut = createSut()
        assertIs<SparkError.SendRefused>(sut.payInvoice("lnbc1", 100uL).exceptionOrNull())

        whenever(sparkService.isConnected).thenReturn(true)
        val noRoute = SdkException.Generic("no route")
        whenever { sparkService.prepareSend(any(), anyOrNull(), anyOrNull()) }.thenAnswer { throw noRoute }
        assertIs<SparkError.SendRefused>(sut.payInvoice("lnbc1", 100uL).exceptionOrNull())

        verify(sparkService, never()).send(any(), anyOrNull())
    }

    @Test
    fun `a cancel landing while spark prepares sends nothing`() = test {
        whenever(sparkService.getInfo()).thenReturn(info(10_000uL))
        whenever(sparkService.isConnected).thenReturn(true)
        var cancelled = false
        val prepared = prepared(feeSats = 0uL)
        whenever { sparkService.prepareSend(any(), anyOrNull(), anyOrNull()) }.thenAnswer {
            cancelled = true
            prepared
        }
        val sut = createSut()

        val result = sut.payInvoice("lnbc1", 100uL, onBeforeSend = { !cancelled })

        assertIs<PaymentAbortedBeforeSend>(result.exceptionOrNull())
        verify(sparkService, never()).send(any(), anyOrNull())
    }

    @Test
    fun `an exit starting while a send prepares sends nothing`() = test {
        whenever(sparkService.getInfo()).thenReturn(info(10_000uL))
        whenever(sparkService.isConnected).thenReturn(true)
        val prepared = prepared(feeSats = 0uL)
        whenever { sparkService.prepareSend(any(), anyOrNull(), anyOrNull()) }.thenReturn(prepared)
        val sut = createSut()
        val paused = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()

        val result = async {
            sut.payInvoice("lnbc1", 100uL, onBeforeSend = {
                paused.complete(Unit)
                resume.await()
                true
            })
        }
        paused.await()
        sut.holdForExit()
        resume.complete(Unit)
        val error = result.await().exceptionOrNull()

        verify(sparkService, never()).send(any(), anyOrNull())
        assertIs<SparkError.SendRefused>(error)
    }

    @Test
    fun `an exit start waits for a send already past its exit check`() = test {
        whenever(sparkService.getInfo()).thenReturn(info(10_000uL))
        whenever(sparkService.isConnected).thenReturn(true)
        val prepared = prepared(feeSats = 0uL)
        whenever { sparkService.prepareSend(any(), anyOrNull(), anyOrNull()) }.thenReturn(prepared)
        val sending = CompletableDeferred<Unit>()
        val sent = CompletableDeferred<Payment>()
        whenever { sparkService.send(any(), anyOrNull()) }.doSuspendableAnswer {
            sending.complete(Unit)
            sent.await()
        }
        val sut = createSut()
        val send = async { sut.payInvoice("lnbc1", 100uL) }
        sending.await()
        sut.holdForExit()

        val idle = async { sut.awaitSpendsIdle() }
        runCurrent()

        assertFalse(idle.isCompleted)
        sent.complete(sentPayment(fees = 0))
        idle.await()
        send.await()
    }

    @Test
    fun `an exit start is refused while a send stays active past the wait`() = test {
        whenever(sparkService.getInfo()).thenReturn(info(10_000uL))
        whenever(sparkService.isConnected).thenReturn(true)
        val prepared = prepared(feeSats = 0uL)
        whenever { sparkService.prepareSend(any(), anyOrNull(), anyOrNull()) }.thenReturn(prepared)
        val sending = CompletableDeferred<Unit>()
        val sent = CompletableDeferred<Payment>()
        whenever { sparkService.send(any(), anyOrNull()) }.doSuspendableAnswer {
            sending.complete(Unit)
            sent.await()
        }
        val sut = createSut()
        val send = async { sut.payInvoice("lnbc1", 100uL) }
        sending.await()
        sut.holdForExit()

        val idle = async { runCatching { sut.awaitSpendsIdle() } }
        advanceTimeBy(2.minutes + 1.seconds)
        runCurrent()

        assertTrue(idle.isCompleted)
        assertIs<SparkExitError>(idle.await().exceptionOrNull())
        sent.complete(sentPayment(fees = 0))
        send.await()
    }

    @Test
    fun `an exit starting while a withdrawal prepares withdraws nothing`() = test {
        whenever(sparkService.isConnected).thenReturn(true)
        val sut = createSut()
        whenever { sparkService.getInfo() }.thenAnswer {
            sut.holdForExit()
            info(10_000uL)
        }
        whenever { sparkService.prepareSend(any(), anyOrNull(), anyOrNull()) }
            .thenReturn(withdrawal(expiresAt = now.epochSeconds.toULong() + 600uL))

        val error = sut.withdrawAll(ADDRESS, confirmedFeeSats = 500uL).exceptionOrNull()

        verify(sparkService, never()).send(any(), anyOrNull())
        assertIs<SparkError.SendRefused>(error)
    }

    @Test
    fun `an expired invoice spark refuses is a typed refusal`() = test {
        whenever(sparkService.getInfo()).thenReturn(info(10_000uL))
        whenever(sparkService.isConnected).thenReturn(true)
        val expired = SdkException.InvalidInput("Invoice has expired")
        whenever { sparkService.prepareSend(any(), anyOrNull(), anyOrNull()) }.thenAnswer { throw expired }
        val sut = createSut()

        assertIs<SparkError.InvoiceExpired>(sut.payInvoice("lnbc1", 100uL).exceptionOrNull())

        val prepared = prepared(feeSats = 0uL)
        whenever { sparkService.prepareSend(any(), anyOrNull(), anyOrNull()) }.thenReturn(prepared)
        whenever { sparkService.send(any(), anyOrNull()) }.thenAnswer { throw expired }
        assertIs<SparkError.InvoiceExpired>(sut.payInvoice("lnbc1", 100uL).exceptionOrNull())
    }

    @Test
    fun `an invoice that expired inside the spark send no longer holds the node`() = test {
        whenever(sparkService.getInfo()).thenReturn(info(10_000uL))
        whenever(sparkService.isConnected).thenReturn(true)
        val prepared = prepared(feeSats = 0uL)
        whenever { sparkService.prepareSend(any(), anyOrNull(), anyOrNull()) }.thenReturn(prepared)
        whenever { sparkService.send(any(), anyOrNull()) }
            .thenAnswer { throw SdkException.InvalidInput("Invoice has expired") }
        val sut = createSut()

        assertIs<SparkError.InvoiceExpired>(sut.payInvoice("lnbc1", 100uL).exceptionOrNull())

        verifyBlocking(cacheStore) { dropSparkUnsentSend("hash", true, null) }
    }

    @Test
    fun `a short balance inside the spark send stays pending, also while the operators show no send of it`() = test {
        whenever(sparkService.getInfo()).thenReturn(info(10_000uL))
        whenever(sparkService.isConnected).thenReturn(true)
        val prepared = unexpiredPrepared()
        whenever(sparkService.prepareSend(any(), anyOrNull(), anyOrNull())).thenReturn(prepared)
        // Spark selects leaves again after an operator error, so the balance can be short as its transfer goes out.
        whenever(sparkService.send(any(), anyOrNull())).thenAnswer { throw SdkException.InsufficientFunds(null) }
        sendStatus = { null }
        val store = CacheStore(InMemoryDataStore(AppCacheData()), clock)
        val sut = createSut(store)

        assertIs<PaymentPendingException>(sut.payInvoice("lnbc1", 100uL).exceptionOrNull())

        assertTrue("hash" in store.data.first().sparkUncertainSends)
        assertTrue("hash" in store.data.first().sparkSendHashes, "the node could pay the invoice again")
    }

    @Test
    fun `a spark refusal stays a refusal when dropping the unsent send fails`() = test {
        whenever(sparkService.getInfo()).thenReturn(info(10_000uL))
        whenever(sparkService.isConnected).thenReturn(true)
        val prepared = prepared(feeSats = 0uL)
        whenever(sparkService.prepareSend(any(), anyOrNull(), anyOrNull())).thenReturn(prepared)
        whenever(sparkService.send(any(), anyOrNull())).thenAnswer {
            throw SdkException.InvalidInput("invoice has expired")
        }
        val diskFull = IOException("disk full")
        whenever(cacheStore.dropSparkUnsentSend(any(), any(), anyOrNull())).thenAnswer { throw diskFull }
        val sut = createSut()

        val error = sut.payInvoice("lnbc1", 100uL).exceptionOrNull()

        assertIs<SparkError.InvoiceExpired>(error)
    }

    @Test
    fun `a spark send over the fee limit is refused before it leaves`() = test {
        whenever(sparkService.getInfo()).thenReturn(info(10_000uL))
        whenever(sparkService.isConnected).thenReturn(true)
        val prepared = prepared(feeSats = 2uL)
        whenever { sparkService.prepareSend(any(), anyOrNull(), anyOrNull()) }.thenReturn(prepared)
        val sut = createSut()

        assertIs<SparkError.SendRefused>(sut.payInvoice("lnbc1", 100uL, maxTotalFeeMsat = 1_999uL).exceptionOrNull())
        verify(sparkService, never()).send(any(), anyOrNull())

        whenever { sparkService.send(any(), anyOrNull()) }.thenReturn(sentPayment(fees = 2))
        assertEquals("hash", sut.payInvoice("lnbc1", 100uL, maxTotalFeeMsat = 2_000uL).getOrThrow())
    }

    @Test
    fun `a new spark send over the balance with its fee is refused before it leaves`() = test {
        whenever(sparkService.isConnected).thenReturn(true)
        val prepared = prepared(feeSats = 2uL)
        whenever { sparkService.prepareSend(any(), anyOrNull(), anyOrNull()) }.thenReturn(prepared)
        whenever { sparkService.send(any(), anyOrNull()) }.thenReturn(sentPayment(fees = 2))
        whenever(sparkService.getInfo()).thenReturn(info(101uL))
        val store = CacheStore(InMemoryDataStore(AppCacheData()), clock)
        val sut = createSut(store)

        assertIs<SparkError.SendOverBalance>(sut.payInvoice("lnbc1", 100uL).exceptionOrNull())
        verify(sparkService, never()).send(any(), anyOrNull())
        val kept = store.data.first()
        assertEquals(emptyList(), kept.sparkSendHashes)
        assertEquals(emptyMap(), kept.sparkUncertainSends)
        assertEquals(emptyMap(), kept.sparkSendAttempts)

        whenever(sparkService.getInfo()).thenReturn(info(102uL))
        assertEquals("hash", sut.payInvoice("lnbc1", 100uL).getOrThrow())
    }

    @Test
    fun `a balance that can't be read refuses no spark send`() = test {
        whenever(sparkService.isConnected).thenReturn(true)
        val prepared = prepared(feeSats = 2uL)
        whenever { sparkService.prepareSend(any(), anyOrNull(), anyOrNull()) }.thenReturn(prepared)
        whenever { sparkService.send(any(), anyOrNull()) }.thenReturn(sentPayment(fees = 2))
        whenever(sparkService.getInfo()).thenThrow(IllegalStateException("unreadable"))

        assertEquals("hash", createSut().payInvoice("lnbc1", 100uL).getOrThrow())
    }

    @Test
    fun `a swap that runs or ended whole leaves the balance known for a spark send`() = test {
        val started = AutoOptimizationEvent.Started(1u)
        val cases = listOf<List<AutoOptimizationEvent>>(
            listOf(started),
            listOf(started, AutoOptimizationEvent.RoundCompleted(1u, 2u)),
            listOf(started, AutoOptimizationEvent.Completed),
            listOf(AutoOptimizationEvent.Skipped),
        )
        stubSendsOverBalance()
        for (events in cases) {
            val sut = createSut(CacheStore(InMemoryDataStore(AppCacheData()), clock))
            sut.start(0).getOrThrow()
            runCurrent()
            events.forEach { sparkEvents.emit(SdkEvent.AutoOptimization(it)) }
            runCurrent()

            assertIs<SparkError.SendOverBalance>(sut.payInvoice("lnbc1", 100uL).exceptionOrNull(), "$events")
        }
        verify(sparkService, never()).send(any(), anyOrNull())
    }

    @Test
    fun `a swap cut short refuses no spark send until spark synced after its grace`() = test {
        val started = AutoOptimizationEvent.Started(1u)
        val cuts = listOf<AutoOptimizationEvent>(
            AutoOptimizationEvent.Cancelled,
            AutoOptimizationEvent.Failed("operators unreachable"),
        )
        // Whatever a later optimization does, the leaves of the earlier one are still out.
        for (events in cuts.flatMap { cut -> laterOptimizations().map { listOf(started, cut) + it } }) {
            assertRefusesOnlyAfterGrace(AppCacheData(), events)
        }
    }

    @Test
    fun `a swap the app's close cut short refuses no spark send until spark synced after its grace`() = test {
        val closed = AppCacheData(sparkOptimizationActivityAt = now.toEpochMilliseconds())
        for (events in laterOptimizations()) assertRefusesOnlyAfterGrace(closed, events)
    }

    private fun laterOptimizations() = listOf<List<AutoOptimizationEvent>>(
        emptyList(),
        listOf(AutoOptimizationEvent.Skipped),
        listOf(AutoOptimizationEvent.Started(1u)),
        listOf(AutoOptimizationEvent.Started(1u), AutoOptimizationEvent.Completed),
    )

    /** Spark has no sats for the send, which [events] leave unknown until it synced 330 seconds after them. */
    private suspend fun TestScope.assertRefusesOnlyAfterGrace(
        saved: AppCacheData,
        events: List<AutoOptimizationEvent>,
    ) {
        for ((syncedAfter, isRefused) in listOf(330.seconds to false, 331.seconds to true)) {
            stubSendsOverBalance()
            val sut = createSut(CacheStore(InMemoryDataStore(saved), clock))
            sut.start(0).getOrThrow()
            runCurrent()
            events.forEach { sparkEvents.emit(SdkEvent.AutoOptimization(it)) }
            runCurrent()
            val syncedAt = (now + syncedAfter).epochSeconds.toULong()
            whenever(sparkService.getInfo()).thenReturn(info(0uL).copy(lastSyncedAt = syncedAt))

            val sent = sut.payInvoice("lnbc1", 100uL)

            val case = "$events, synced after $syncedAfter"
            if (isRefused) {
                assertIs<SparkError.SendOverBalance>(sent.exceptionOrNull(), case)
            } else {
                assertEquals("hash", sent.getOrNull(), case)
            }
        }
    }

    private suspend fun stubSendsOverBalance() {
        whenever(sparkService.isSupported).thenReturn(true)
        whenever(sparkService.isConnected).thenReturn(true)
        val prepared = prepared(feeSats = 2uL)
        whenever { sparkService.prepareSend(any(), anyOrNull(), anyOrNull()) }.thenReturn(prepared)
        whenever { sparkService.send(any(), anyOrNull()) }.thenReturn(sentPayment(fees = 2))
        whenever(sparkService.getInfo()).thenReturn(info(0uL))
    }

    @Test
    fun `a spark send that ended in doubt leaves the balance unknown for the next one`() = test {
        for (isRestarted in listOf(false, true)) {
            stubSendsByHash()
            whenever(sparkService.getInfo()).thenReturn(info(1_000uL))
            whenever { sparkService.send(any(), anyOrNull()) }.thenAnswer { throw IOException("operators unreachable") }
            val store = CacheStore(InMemoryDataStore(AppCacheData()), clock)
            val sut = createSut(store)
            assertIs<PaymentPendingException>(sut.payInvoice("one", 600uL).exceptionOrNull())

            whenever(sparkService.getInfo()).thenReturn(info(0uL))
            doReturn(sentPayment(fees = 0).withHash("two")).whenever(sparkService).send(any(), anyOrNull())
            val next = if (isRestarted) createSut(store) else sut

            assertEquals("two", next.payInvoice("two", 600uL).getOrNull(), "Restarted: $isRestarted")
        }
    }

    @Test
    fun `a spark send whose retry went out leaves the balance known for the next one`() = test {
        stubSendsByHash()
        whenever(sparkService.getInfo()).thenReturn(info(1_000uL))
        var sends = 0
        whenever { sparkService.send(any(), anyOrNull()) }.thenAnswer {
            if (++sends == 1) throw leafSelectionFailure()
            sentPayment(fees = 0).withHash("one")
        }
        val sut = createSut(CacheStore(InMemoryDataStore(AppCacheData()), clock))
        assertEquals("one", sut.payInvoice("one", 600uL).getOrThrow())
        assertEquals(2, sends)
        whenever(sparkService.getInfo()).thenReturn(info(400uL))

        assertIs<SparkError.SendOverBalance>(sut.payInvoice("two", 600uL).exceptionOrNull())
    }

    @Test
    fun `of two spark sends at once the second is refused once the first took its sats`() = test {
        stubSendsByHash()
        var balanceSats = 1_000uL
        whenever(sparkService.getInfo()).thenAnswer { info(balanceSats) }
        whenever { sparkService.send(any(), anyOrNull()) }.thenAnswer {
            balanceSats -= 600uL
            sentPayment(fees = 0).withHash(sentHash(it.getArgument(0)))
        }
        val store = CacheStore(InMemoryDataStore(AppCacheData()), clock)
        val sut = createSut(store)
        val authorization = CompletableDeferred<Boolean>()
        var checks = 0
        // Held up in its last check, after its balance was read.
        val first = async {
            sut.payInvoice("one", 600uL, onBeforeSend = { if (++checks < 2) true else authorization.await() })
        }
        runCurrent()
        assertEquals(2, checks)
        val second = async { sut.payInvoice("two", 600uL) }
        runCurrent()
        verify(sparkService, never()).send(any(), anyOrNull())
        // The second one is quoted only after its wait.
        verify(sparkService).prepareSend(any(), anyOrNull(), anyOrNull())

        authorization.complete(true)
        runCurrent()

        assertEquals("one", first.await().getOrThrow())
        assertIs<SparkError.SendOverBalance>(second.await().exceptionOrNull())
        verify(sparkService).send(any(), anyOrNull())
        assertFalse("two" in store.data.first().sparkUncertainSends)
        assertFalse("two" in store.data.first().sparkSendHashes)
    }

    @Test
    fun `the next spark send waits until spark synced a pending one and the payer of that doesn't`() = test {
        val synced = CompletableDeferred<Unit>()
        val sut = stubPendingSend(synced)
        val first = async { sut.payInvoice("one", 600uL) }
        val second = async { sut.payInvoice("two", 600uL) }
        runCurrent()
        assertTrue(first.isCompleted)
        assertEquals("one", first.await().getOrThrow())
        assertFalse(second.isCompleted)

        synced.complete(Unit)
        runCurrent()

        assertTrue(second.isCompleted)
        assertIs<SparkError.SendOverBalance>(second.await().exceptionOrNull())
        verify(sparkService).send(any(), anyOrNull())
    }

    @Test
    fun `a sync that hangs or fails after a pending spark send holds up the next ones only for a while`() = test {
        val failed = info(1_000uL).copy(lastSyncError = SyncError.Network("operators unreachable"))
        for (isHanging in listOf(true, false)) {
            val synced = CompletableDeferred<Unit>()
            val sut = stubPendingSend(synced)
            if (!isHanging) {
                // Spark also answers a sync that failed.
                synced.complete(Unit)
                whenever(sparkService.getInfo()).thenReturn(failed)
            }
            assertEquals("one", sut.payInvoice("one", 600uL).getOrThrow())
            runCurrent()
            // Later, so it isn't the limit of its own wait that lets it go on.
            advanceTimeBy(10.seconds)
            val second = async { sut.payInvoice("two", 600uL) }

            advanceTimeBy(20.seconds)
            assertFalse(second.isCompleted, "Hanging: $isHanging")
            runCurrent()

            assertTrue(second.isCompleted, "Hanging: $isHanging")
            assertEquals("two", second.await().getOrThrow())
            synced.complete(Unit)
        }
    }

    @Test
    fun `a pending spark send's turn holds up no exit and ends with spark's connection`() = test {
        for (isWiped in listOf(false, true)) {
            val sut = stubPendingSend(synced = CompletableDeferred())
            clearInvocations(sparkService)
            assertEquals("one", sut.payInvoice("one", 600uL).getOrThrow())
            val second = async { sut.payInvoice("two", 100uL) }
            runCurrent()
            assertFalse(second.isCompleted)
            assertNotNull(withTimeoutOrNull(1L) { sut.awaitSpendsIdle() }, "The turn held up an exit")

            if (isWiped) {
                connectionRecovery.withIdentityChange { sut.wipe(0).getOrThrow() }
            } else {
                sut.setExiting(true)
            }
            runCurrent()

            assertTrue(second.isCompleted, "The turn went on, wiped: $isWiped")
            val error = second.await().exceptionOrNull()
            if (isWiped) assertIs<PaymentPendingException>(error) else assertIs<SparkError.SendRefused>(error)
            verify(sparkService).send(any(), anyOrNull())
        }
    }

    @Test
    fun `a spark send told as pending after its connection ended holds up no later one`() = test {
        val sut = stubPendingSend(synced = CompletableDeferred())
        doSuspendableAnswer {
            val hash = sentHash(it.getArgument(0))
            if (hash == "one") {
                // An exit began and ended before the send returned.
                sut.setExiting(true)
                sut.setExiting(false)
            }
            val status = if (hash == "one") PaymentStatus.PENDING else PaymentStatus.COMPLETED
            sentPayment(fees = 0).withHash(hash).copy(status = status)
        }.whenever(sparkService).send(any(), anyOrNull())
        assertEquals("one", sut.payInvoice("one", 600uL).getOrThrow())

        val second = async { sut.payInvoice("two", 100uL) }
        runCurrent()

        assertTrue(second.isCompleted)
        assertEquals("two", second.await().getOrThrow())
    }

    @Test
    fun `the next spark send also waits for the sync of a pending one that went on without its turn`() = test {
        val synced = CompletableDeferred<Unit>()
        val sut = stubPendingSend(synced)
        val hanging = CompletableDeferred<Payment>()
        doSuspendableAnswer {
            val hash = sentHash(it.getArgument(0))
            val payment = sentPayment(fees = 0).withHash(hash)
            when (hash) {
                "slow" -> hanging.await()
                "one" -> payment.copy(status = PaymentStatus.PENDING)
                else -> payment
            }
        }.whenever(sparkService).send(any(), anyOrNull())
        val slow = async { sut.payInvoice("slow", 100uL) }
        runCurrent()
        val first = async { sut.payInvoice("one", 600uL) }
        advanceTimeBy(31.seconds)
        assertTrue(first.isCompleted)
        assertEquals("one", first.await().getOrThrow())
        hanging.complete(sentPayment(fees = 0).withHash("slow"))
        assertEquals("slow", slow.await().getOrThrow())

        val second = async { sut.payInvoice("two", 600uL) }
        runCurrent()
        assertFalse(second.isCompleted)
        synced.complete(Unit)
        runCurrent()

        assertTrue(second.isCompleted)
        assertIs<SparkError.SendOverBalance>(second.await().exceptionOrNull())
    }

    /** As Spark does, tells the send of "one" as pending at once and takes its 600 of 1,000 sats only at a sync. */
    private suspend fun stubPendingSend(synced: CompletableDeferred<Unit>): SparkRepo {
        stubSendsByHash()
        var balanceSats = 1_000uL
        whenever(sparkService.getInfo()).thenAnswer { info(balanceSats) }
        // In this form stubbing them again doesn't run the answers before.
        doSuspendableAnswer {
            synced.await()
            balanceSats = 400uL
        }.whenever(sparkService).syncWallet()
        doSuspendableAnswer {
            val hash = sentHash(it.getArgument(0))
            val status = if (hash == "one") PaymentStatus.PENDING else PaymentStatus.COMPLETED
            sentPayment(fees = 0).withHash(hash).copy(status = status)
        }.whenever(sparkService).send(any(), anyOrNull())
        return createSut(CacheStore(InMemoryDataStore(AppCacheData()), clock))
    }

    @Test
    fun `a spark send that hangs holds up the next one only for a while`() = test {
        stubSendsByHash()
        whenever(sparkService.getInfo()).thenReturn(info(1_000uL))
        val hanging = CompletableDeferred<Payment>()
        whenever { sparkService.send(any(), anyOrNull()) }.doSuspendableAnswer {
            val hash = sentHash(it.getArgument(0))
            if (hash == "one") hanging.await() else sentPayment(fees = 0).withHash(hash)
        }
        val sut = createSut(CacheStore(InMemoryDataStore(AppCacheData()), clock))
        val first = async { sut.payInvoice("one", 600uL) }
        runCurrent()
        val second = async { sut.payInvoice("two", 600uL) }
        runCurrent()

        // Awaiting it would move the time on, so each side of the limit is checked before that.
        advanceTimeBy(30.seconds)
        assertFalse(second.isCompleted)
        runCurrent()
        assertTrue(second.isCompleted)

        assertEquals("two", second.await().getOrThrow())
        hanging.complete(sentPayment(fees = 0).withHash("one"))
        assertEquals("one", first.await().getOrThrow())
    }

    @Test
    fun `a spark quote that hangs as spark reconnects holds up no later send and is discarded`() = test {
        stubSendsByHash()
        whenever(sparkService.getInfo()).thenReturn(info(1_000uL))
        val hanging = CompletableDeferred<Unit>()
        val sut = createSut(CacheStore(InMemoryDataStore(AppCacheData()), clock))
        val quoted = sparkService.prepareSend("one", 600uL)
        whenever { sparkService.prepareSend(eq("one"), anyOrNull(), anyOrNull()) }.doSuspendableAnswer {
            hanging.await()
            quoted
        }
        whenever { sparkService.send(any(), anyOrNull()) }.thenReturn(sentPayment(fees = 0).withHash("two"))
        val first = async { sut.payInvoice("one", 600uL) }
        runCurrent()
        assertFalse(first.isCompleted)
        // An exit began and was cancelled before the quote came.
        sut.setExiting(true).getOrThrow()
        sut.setExiting(false).getOrThrow()

        val second = async { sut.payInvoice("two", 600uL) }
        runCurrent()
        assertTrue(second.isCompleted)
        assertEquals("two", second.await().getOrThrow())

        hanging.complete(Unit)
        assertIs<SparkError.SendRefused>(first.await().exceptionOrNull())
        verify(sparkService).send(any(), anyOrNull())
    }

    @Test
    fun `a spark quote that comes after spark reconnected tells an invoice paid meanwhile as paid`() = test {
        stubSendsByHash()
        whenever(sparkService.getInfo()).thenReturn(info(1_000uL))
        val hanging = CompletableDeferred<Unit>()
        val quoted = sparkService.prepareSend("one", 600uL)
        doSuspendableAnswer {
            hanging.await()
            quoted
        }.whenever(sparkService).prepareSend(any(), anyOrNull(), anyOrNull())
        val sut = createSut(CacheStore(InMemoryDataStore(AppCacheData()), clock))
        val sent = async { sut.payInvoice("one", 600uL) }
        runCurrent()
        sut.setExiting(true).getOrThrow()
        sut.setExiting(false).getOrThrow()
        whenever { sparkService.listPayments() }.thenReturn(listOf(sentPayment(fees = 0).withHash("one")))

        hanging.complete(Unit)

        assertEquals("one", sent.await().getOrThrow())
        verify(sparkService, never()).send(any(), anyOrNull())
    }

    @Test
    fun `a spark quote asked for as spark disconnects holds up no send of the next connection`() = test {
        for (isWiped in listOf(false, true)) {
            stubSendsByHash()
            whenever(sparkService.getInfo()).thenReturn(info(1_000uL))
            val quotes = listOf("one", "two").associateWith { sparkService.prepareSend(it, 600uL) }
            clearInvocations(sparkService)
            val hanging = CompletableDeferred<Unit>()
            doSuspendableAnswer {
                val invoice = it.getArgument<String>(0)
                if (invoice == "one") hanging.await()
                quotes.getValue(invoice)
            }.whenever(sparkService).prepareSend(any(), anyOrNull(), anyOrNull())
            doReturn(sentPayment(fees = 0).withHash("two")).whenever(sparkService).send(any(), anyOrNull())
            val disconnected = CompletableDeferred<Unit>()
            doSuspendableAnswer { disconnected.await() }.whenever(sparkService).disconnect()
            doSuspendableAnswer { disconnected.await() }.whenever(sparkService).wipeStorage(any())
            val sut = createSut(CacheStore(InMemoryDataStore(AppCacheData()), clock))
            val ending = async { if (isWiped) sut.wipe(0) else sut.setExiting(false, reconnect = true) }
            runCurrent()
            val first = async { sut.payInvoice("one", 600uL) }
            runCurrent()
            assertFalse(ending.isCompleted, "Wiped: $isWiped")
            verify(sparkService).prepareSend(eq("one"), eq(600uL), anyOrNull())
            disconnected.complete(Unit)
            runCurrent()
            ending.await().getOrThrow()

            val second = async { sut.payInvoice("two", 600uL) }
            runCurrent()
            assertTrue(second.isCompleted, "Wiped: $isWiped")
            assertEquals("two", second.await().getOrThrow())

            hanging.complete(Unit)
            assertIs<SparkError.SendRefused>(first.await().exceptionOrNull(), "Wiped: $isWiped")
            verify(sparkService).send(any(), anyOrNull())
        }
    }

    @Test
    fun `a spark send held up in its last check as spark reconnects is not sent`() = test {
        stubSendsByHash()
        whenever(sparkService.getInfo()).thenReturn(info(1_000uL))
        whenever { sparkService.send(any(), anyOrNull()) }.thenReturn(sentPayment(fees = 0).withHash("one"))
        val store = CacheStore(InMemoryDataStore(AppCacheData()), clock)
        val sut = createSut(store)
        var checks = 0

        val sent = sut.payInvoice(
            "one",
            600uL,
            onBeforeSend = {
                if (++checks == 2) {
                    sut.setExiting(true).getOrThrow()
                    sut.setExiting(false).getOrThrow()
                }
                true
            },
        )

        assertIs<SparkError.SendRefused>(sent.exceptionOrNull())
        verify(sparkService, never()).send(any(), anyOrNull())
        assertFalse("one" in store.data.first().sparkUncertainSends)
    }

    @Test
    fun `a spark send that waited for its turn as spark reconnected takes one of the new connection`() = test {
        stubSendsByHash()
        whenever(sparkService.getInfo()).thenReturn(info(1_000uL))
        val calls = listOf("one", "two", "slow").associateWith { CompletableDeferred<Payment>() }
        doSuspendableAnswer { calls.getValue(sentHash(it.getArgument(0))).await() }
            .whenever(sparkService).send(any(), anyOrNull())
        val sut = createSut(CacheStore(InMemoryDataStore(AppCacheData()), clock))
        val sends = listOf(async { sut.payInvoice("one", 100uL) }, async { sut.payInvoice("two", 100uL) })
        runCurrent()
        sut.setExiting(true).getOrThrow()
        sut.setExiting(false).getOrThrow()
        calls.getValue("one").complete(sentPayment(fees = 0).withHash("one"))
        runCurrent()
        assertEquals("one", sends.first().await().getOrThrow())

        val third = async { sut.payInvoice("slow", 100uL) }
        runCurrent()

        // The second one is sending by now, so the third waits behind it.
        verify(sparkService, times(2)).send(any(), anyOrNull())
        calls.getValue("two").complete(sentPayment(fees = 0).withHash("two"))
        calls.getValue("slow").complete(sentPayment(fees = 0).withHash("slow"))
        assertEquals("two", sends.last().await().getOrThrow())
        assertEquals("slow", third.await().getOrThrow())
    }

    @Test
    fun `a spark send that waited stays pending once its invoice is being paid elsewhere`() = test {
        stubSendsByHash()
        val pending = sentPayment(fees = 0).withHash("two").copy(id = "watch", status = PaymentStatus.PENDING)
        for (isListed in listOf(true, false)) {
            watchGuards.sends = emptyList()
            whenever { sparkService.listPayments() }.thenReturn(emptyList())
            whenever(sparkService.getInfo()).thenReturn(info(1_000uL))
            val firstCall = CompletableDeferred<Payment>()
            doSuspendableAnswer {
                val hash = sentHash(it.getArgument(0))
                if (hash == "one") firstCall.await() else sentPayment(fees = 0).withHash(hash)
            }.whenever(sparkService).send(any(), anyOrNull())
            clearInvocations(sparkService)
            val sut = createSut(CacheStore(InMemoryDataStore(AppCacheData()), clock))
            val first = async { sut.payInvoice("one", 100uL) }
            runCurrent()
            val second = async { sut.payInvoice("two", 600uL) }
            runCurrent()

            if (isListed) {
                whenever { sparkService.listPayments() }.thenReturn(listOf(pending))
            } else {
                watchGuards.sends = listOf(open("watch", paymentHash = "two"))
            }
            whenever(sparkService.getInfo()).thenReturn(info(400uL))
            firstCall.complete(sentPayment(fees = 0).withHash("one"))

            assertEquals("one", first.await().getOrThrow())
            assertIs<PaymentPendingException>(second.await().exceptionOrNull(), "Listed: $isListed")
            verify(sparkService).send(any(), anyOrNull())
        }
    }

    @Test
    fun `an invoice the watch paid since the send began is paid, also when the balance lacks it by then`() = test {
        stubSendsByHash()
        whenever(sparkService.getInfo()).thenReturn(info(1_000uL))
        val store = CacheStore(InMemoryDataStore(AppCacheData()), clock)
        val sut = createSut(store)
        val paid = sentPayment(fees = 0).withHash("two").copy(id = "watch")

        val sent = sut.payInvoice(
            "two",
            600uL,
            onBeforeSend = {
                // After this phone's first look at the list.
                whenever { sparkService.listPayments() }.thenReturn(listOf(paid))
                whenever(sparkService.getInfo()).thenReturn(info(400uL))
                true
            },
        )

        assertEquals("two", sent.getOrThrow())
        assertFalse("two" in store.data.first().sparkUncertainSends)
        verify(sparkService, never()).send(any(), anyOrNull())
    }

    @Test
    fun `a spark send that hangs as its wallet is wiped holds up none of the next wallet's`() = test {
        stubSendsByHash()
        whenever(sparkService.getInfo()).thenReturn(info(1_000uL))
        val calls = ArrayDeque(List(2) { CompletableDeferred<Payment>() })
        val (wiped, next) = calls.toList()
        doSuspendableAnswer {
            val hash = sentHash(it.getArgument(0))
            if (hash == "one") calls.removeFirst().await() else sentPayment(fees = 0).withHash(hash)
        }.whenever(sparkService).send(any(), anyOrNull())
        val store = CacheStore(InMemoryDataStore(AppCacheData()), clock)
        val sut = createSut(store)
        val first = async { sut.payInvoice("one", 100uL) }
        runCurrent()

        connectionRecovery.withIdentityChange {
            sut.wipe(0).getOrThrow()
            store.reset()
        }
        val second = async { sut.payInvoice("two", 100uL) }
        runCurrent()
        assertTrue(second.isCompleted)
        assertEquals("two", second.await().getOrThrow())

        // The next wallet pays the same invoice, and goes on with it once the wiped one's send was refused for good.
        val same = async { sut.payInvoice("one", 100uL) }
        runCurrent()
        val kept = store.data.first()
        assertTrue("one" in kept.sparkUncertainSends)
        wiped.completeExceptionally(SdkException.InvalidInput("Invoice has expired"))
        runCurrent()
        assertTrue(first.isCompleted)
        assertEquals(kept, store.data.first())
        assertTrue(sut.isSendInFlight("one"))

        next.complete(sentPayment(fees = 0).withHash("one"))
        assertEquals("one", same.await().getOrThrow())
    }

    @Test
    fun `an exit waits only for the sends of its own wallet`() = test {
        stubSendsByHash()
        whenever(sparkService.getInfo()).thenReturn(info(1_000uL))
        val calls = listOf("one", "two").associateWith { CompletableDeferred<Payment>() }
        doSuspendableAnswer { calls.getValue(sentHash(it.getArgument(0))).await() }
            .whenever(sparkService).send(any(), anyOrNull())
        val sut = createSut(CacheStore(InMemoryDataStore(AppCacheData()), clock))
        val wiped = async { sut.payInvoice("one", 100uL) }
        runCurrent()
        connectionRecovery.withIdentityChange { sut.wipe(0).getOrThrow() }

        val first = async { sut.awaitSpendsIdle() }
        runCurrent()
        assertTrue(first.isCompleted, "It waited for the wiped wallet's send")

        // The one that hung ends late, which ends no count of the next wallet's.
        val next = async { sut.payInvoice("two", 100uL) }
        runCurrent()
        calls.getValue("one").complete(sentPayment(fees = 0).withHash("one"))
        wiped.await()
        val second = async { sut.awaitSpendsIdle() }
        runCurrent()
        assertFalse(second.isCompleted, "It missed its own wallet's send")
        calls.getValue("two").complete(sentPayment(fees = 0).withHash("two"))
        next.await().getOrThrow()
        second.await()
    }

    @Test
    fun `a withdrawal that hangs as its wallet is wiped holds up none of the next wallet's`() = test {
        val sut = journaledSpark()
        val calls = ArrayDeque(List(2) { CompletableDeferred<Payment>() })
        val (wiped, next) = calls.toList()
        whenever { sparkService.send(any(), anyOrNull()) }.doSuspendableAnswer { calls.removeFirst().await() }
        val first = async { sut.withdraw("bcrt1qcontact", 20_000uL, null) }
        runCurrent()
        connectionRecovery.withIdentityChange {
            sut.wipe(0).getOrThrow()
            cacheData.value = AppCacheData()
        }
        assertFalse(sut.isWithdrawalSettling("bcrt1qcontact", contact = null))

        val second = async { sut.withdraw("bcrt1qcontact", 20_000uL, null) }
        runCurrent()
        assertFalse(second.isCompleted)
        // The late end of the first leaves the slot with the second.
        wiped.completeExceptionally(SdkException.Generic("closed"))
        first.await()
        val third = sut.withdraw("bcrt1qcontact", 20_000uL, null)
        assertIs<SparkError.WithdrawalPending>(third.exceptionOrNull())

        next.complete(contactWithdrawal())
        assertEquals("withdrawal", second.await().getOrThrow())
    }

    @Test
    fun `a withdrawal that waits as its wallet is wiped takes nothing from the next one`() = test {
        val sut = journaledSpark()
        val approval = CompletableDeferred<Boolean>()
        val toContact = async { sut.withdraw("bcrt1qcontact", 20_000uL, null) { approval.await() } }
        // The balance goes to the wiped wallet's own address, so the next one could never spend it.
        val quote = CompletableDeferred<PrepareSendPaymentResponse>()
        doSuspendableAnswer { quote.await() }.whenever(sparkService).prepareSend(eq(ADDRESS), anyOrNull(), anyOrNull())
        val toSavings = async { sut.withdrawAll(ADDRESS, confirmedFeeSats = 500uL) }
        runCurrent()
        connectionRecovery.withIdentityChange {
            sut.wipe(0).getOrThrow()
            cacheData.value = AppCacheData()
        }

        approval.complete(true)
        quote.complete(withdrawal(expiresAt = now.epochSeconds.toULong() + 600uL))

        assertIs<SparkError.SendRefused>(toContact.await().exceptionOrNull())
        assertIs<SparkError.SendRefused>(toSavings.await().exceptionOrNull())
        assertNull(cacheData.value.pendingSparkWithdrawal)
        verify(sparkService, never()).send(any(), anyOrNull())
    }

    @Test
    fun `an invoice whose wallet is wiped during its last check is paid by no next wallet`() = test {
        val sut = journaledSpark()
        stubSendsByHash()
        val approval = CompletableDeferred<Boolean>()
        var checks = 0
        // The second check is the last step before the send.
        val paying = async { sut.payInvoice("one", 1_000uL) { ++checks < 2 || approval.await() } }
        runCurrent()
        assertEquals(2, checks)
        connectionRecovery.withIdentityChange {
            sut.wipe(0).getOrThrow()
            cacheData.value = AppCacheData()
        }

        approval.complete(true)

        assertIs<PaymentPendingException>(paying.await().exceptionOrNull())
        verify(sparkService, never()).send(any(), anyOrNull())
    }

    @Test
    fun `the next wallet doesn't wait for the balance after a wiped wallet's send`() = test {
        val sut = readySpark(balanceSats = 50_000uL)
        val read = CompletableDeferred<Unit>()
        doSuspendableAnswer {
            read.await()
            info(40_000uL)
        }.whenever(sparkService).getInfo()
        val told = launch { sparkEvents.emit(SdkEvent.PaymentSucceeded(sentPayment(fees = 1))) }
        runCurrent()
        assertTrue(sut.isReadingBalanceAfterSend())

        connectionRecovery.withIdentityChange { sut.wipe(0).getOrThrow() }

        assertFalse(sut.isReadingBalanceAfterSend())
        read.complete(Unit)
        told.join()
    }

    @Test
    fun `a spark send refused after a wipe that failed before it reached spark keeps no hold`() = test {
        stubSendsByHash()
        whenever(sparkService.getInfo()).thenReturn(info(1_000uL))
        val call = CompletableDeferred<Payment>()
        whenever { sparkService.send(any(), anyOrNull()) }.doSuspendableAnswer { call.await() }
        val store = CacheStore(InMemoryDataStore(AppCacheData()), clock)
        val sut = createSut(store)
        val sending = async { sut.payInvoice("one", 100uL) }
        runCurrent()
        assertTrue("one" in store.data.first().sparkUncertainSends)

        val wipe = runCatching { connectionRecovery.withIdentityChange { error("The node didn't stop") } }
        assertTrue(wipe.isFailure)
        call.completeExceptionally(SdkException.InvalidInput("Invoice has expired"))

        assertIs<SparkError.InvoiceExpired>(sending.await().exceptionOrNull())
        assertFalse("one" in store.data.first().sparkUncertainSends)
    }

    /** Spark prepares each invoice with itself as its payment hash. */
    private suspend fun stubSendsByHash() {
        whenever(sparkService.isConnected).thenReturn(true)
        val prepared = listOf("one", "two", "slow").associateWith { hash ->
            val details = mock<Bolt11InvoiceDetails> {
                on { paymentHash } doReturn hash
                on { timestamp } doReturn now.epochSeconds.toULong()
                on { expiry } doReturn 3_600uL
            }
            prepared(feeSats = 0uL).copy(paymentMethod = SendPaymentMethod.Bolt11Invoice(details, null, 0uL))
        }
        // In this form stubbing it again doesn't run the answer before.
        doSuspendableAnswer { prepared.getValue(it.getArgument(0)) }
            .whenever(sparkService).prepareSend(any(), anyOrNull(), anyOrNull())
    }

    private fun sentHash(prepared: PrepareSendPaymentResponse) =
        (prepared.paymentMethod as SendPaymentMethod.Bolt11Invoice).invoiceDetails.paymentHash

    @Test
    fun `a held send under its key goes to spark again whatever the balance is`() = test {
        val sut = startedForRetry(keyedSendStore())
        whenever(sparkService.getInfo()).thenReturn(info(0uL))
        whenever { sparkService.send(any(), anyOrNull()) }.thenReturn(sentPayment(fees = 0))

        assertEquals("hash", sut.payInvoice("lnbc1", 100uL).getOrThrow())
        verify(sparkService).send(any(), eq("hash-0"))
    }

    @Test
    fun `an automatic payment of 20 sats goes out for a fee of 5 sats and not of 6`() = test {
        whenever(sparkService.isConnected).thenReturn(true)
        whenever(sparkService.getInfo()).thenReturn(info(1_000uL))
        val dear = prepared(feeSats = 6uL).copy(amount = BigInteger.valueOf(20))
        val affordable = prepared(feeSats = 5uL).copy(amount = BigInteger.valueOf(20))
        whenever { sparkService.prepareSend(eq("lnbc1"), eq(20uL), anyOrNull()) }.thenReturn(dear, affordable)
        whenever { sparkService.send(any(), anyOrNull()) }
            .thenReturn(sentPayment(fees = 5).copy(amount = BigInteger.valueOf(20)))
        val cap = PaykitBitcoin.automaticFeeCapMsats(20uL)
        val sut = createSut()

        assertIs<SparkError.SendRefused>(sut.payInvoice("lnbc1", 20uL, maxTotalFeeMsat = cap).exceptionOrNull())
        verify(sparkService, never()).send(any(), anyOrNull())

        assertEquals("hash", sut.payInvoice("lnbc1", 20uL, maxTotalFeeMsat = cap).getOrThrow())
        verify(sparkService).send(eq(affordable), anyOrNull())
    }

    @Test
    fun `a spark send goes out whatever the activity list says of its invoice`() = test {
        whenever(sparkService.isSupported).thenReturn(true)
        whenever(sparkService.isConnected).thenReturn(true)
        val prepared = prepared(feeSats = 0uL)
        whenever { sparkService.prepareSend(any(), anyOrNull(), anyOrNull()) }.thenReturn(prepared)
        whenever { sparkService.send(any(), anyOrNull()) }.thenReturn(sentPayment(fees = 0))
        whenever { sparkService.listPayments() }.thenReturn(emptyList())
        stubSyncedAt(now)
        val unreadable = Result.failure<Activity?>(IllegalStateException("unreadable"))
        val paid = Result.success<Activity?>(Activity.Lightning(storedSend(PaymentState.SUCCEEDED)))

        for (stored in listOf(unreadable, paid)) {
            val sut = createSut()
            sut.start(0).getOrThrow()
            whenever { activityRepo.getActivity(eq("hash"), any()) }.thenReturn(stored)
            assertEquals("hash", sut.payInvoice("lnbc1", 100uL).getOrThrow())
        }

        // Under one key, which Spark pays once.
        val keys = argumentCaptor<String>()
        verify(sparkService, times(2)).send(any(), keys.capture())
        assertEquals(1, keys.allValues.toSet().size)
    }

    @Test
    fun `a spark withdrawal pays the quote its fee estimate priced while it holds`() = test {
        whenever(sparkService.isConnected).thenReturn(true)
        whenever { sparkService.getInfo() }.thenReturn(info(10_000uL))
        val held = withdrawal(expiresAt = now.epochSeconds.toULong() + 600uL)
        whenever { sparkService.prepareSend(any(), anyOrNull(), anyOrNull()) }.thenReturn(held)
        whenever { sparkService.send(any(), anyOrNull()) }.thenReturn(sentPayment(fees = 0))
        val sut = createSut()

        assertEquals(500uL, sut.estimateWithdrawAllFeeSats(ADDRESS).getOrThrow())
        sut.withdrawAll(ADDRESS, confirmedFeeSats = 500uL).getOrThrow()

        verify(sparkService, times(1)).prepareSend(any(), anyOrNull(), anyOrNull())
        verify(sparkService).send(held)
    }

    @Test
    fun `a spark withdrawal is not priced once an emergency exit started`() = test {
        whenever(sparkService.isConnected).thenReturn(true)
        whenever(sparkService.getInfo()).thenReturn(info(10_000uL))
        val sut = createSut()
        val held = withdrawal(expiresAt = now.epochSeconds.toULong() + 600uL)
        whenever(sparkService.prepareSend(any(), anyOrNull(), anyOrNull())).thenAnswer {
            sut.holdForExit()
            held
        }

        assertIs<SparkError.SendRefused>(sut.estimateWithdrawAllFeeSats(ADDRESS).exceptionOrNull())
        assertIs<SparkError.SendRefused>(sut.estimateWithdrawAllFeeSats("bcrt1qother").exceptionOrNull())
        verify(sparkService, times(1)).prepareSend(any(), anyOrNull(), anyOrNull())
    }

    @Test
    fun `a spark withdrawal asks again once its quote expired or the address changed`() = test {
        whenever(sparkService.isConnected).thenReturn(true)
        whenever { sparkService.getInfo() }.thenReturn(info(10_000uL))
        val expiring = withdrawal(expiresAt = now.epochSeconds.toULong() + 10uL)
        whenever { sparkService.prepareSend(any(), anyOrNull(), anyOrNull()) }.thenReturn(expiring)
        val sut = createSut()

        sut.estimateWithdrawAllFeeSats(ADDRESS).getOrThrow()
        sut.estimateWithdrawAllFeeSats(ADDRESS).getOrThrow()
        verify(sparkService, times(2)).prepareSend(any(), anyOrNull(), anyOrNull())

        whenever { sparkService.prepareSend(any(), anyOrNull(), anyOrNull()) }
            .thenReturn(withdrawal(expiresAt = now.epochSeconds.toULong() + 600uL))
        sut.estimateWithdrawAllFeeSats(ADDRESS).getOrThrow()
        sut.estimateWithdrawAllFeeSats("bcrt1qother").getOrThrow()
        sut.estimateWithdrawAllFeeSats("BCRT1QOTHER").getOrThrow()
        verify(sparkService, times(4)).prepareSend(any(), anyOrNull(), anyOrNull())
    }

    @Test
    fun `a spark send past its deadline never leaves`() = test {
        whenever(sparkService.getInfo()).thenReturn(info(10_000uL))
        whenever(sparkService.isConnected).thenReturn(true)
        val prepared = prepared(feeSats = 0uL)
        whenever { sparkService.prepareSend(any(), anyOrNull(), anyOrNull()) }.thenReturn(prepared)
        val sut = createSut()

        val result = sut.payInvoice("lnbc1", 100uL, paymentDeadlineAt = now - 1.minutes)

        assertIs<ServiceError.PaymentDeadlineExpired>(result.exceptionOrNull())
        verify(sparkService, never()).send(any(), anyOrNull())
    }

    @Test
    fun `a failure inside the spark send is pending, not failed`() = test {
        whenever(sparkService.isConnected).thenReturn(true)
        val prepared = prepared(feeSats = 0uL)
        whenever { sparkService.prepareSend(any(), anyOrNull(), anyOrNull()) }.thenReturn(prepared)
        whenever { sparkService.send(any(), anyOrNull()) }.thenAnswer { throw SdkException.Generic("timeout") }
        whenever { sparkService.getInfo() }.thenReturn(
            info(10_000uL).copy(lastSyncedAt = now.epochSeconds.toULong() + 1uL)
        )

        val sut = createSut()
        val events = mutableListOf<Event>()
        backgroundScope.launch { sut.nodeEvents.collect { events += it } }
        runCurrent()

        val error = sut.payInvoice("lnbc1", 100uL).exceptionOrNull()
        advanceUntilIdle()

        assertEquals("hash", assertIs<PaymentPendingException>(error).paymentHash)
        // Spark synced after the failure and holds no such send, so nothing left and the pending send ends as failed.
        assertEquals("hash", assertIs<Event.PaymentFailed>(events.single()).paymentHash)
    }

    @Test
    fun `a max send keeps the routing fee spark quotes for its whole balance`() = test {
        whenever { sparkService.getInfo() }.thenReturn(info(100_000uL))
        val details = mock<Bolt11InvoiceDetails> { on { paymentHash } doReturn "hash" }
        val wholeBalance = PrepareSendPaymentResponse(
            paymentMethod = SendPaymentMethod.Bolt11Invoice(details, null, 400uL),
            amount = BigInteger.valueOf(99_600),
            tokenIdentifier = null,
            conversionEstimate = null,
            feePolicy = FeePolicy.FEES_INCLUDED,
        )
        whenever { sparkService.prepareSend("lnbc1", 100_000uL, FeePolicy.FEES_INCLUDED) }.thenReturn(wholeBalance)

        val reserve = createSut().maxSendReserveSats("lnbc1").getOrThrow()

        // The service fee alone leaves 99_750 sendable; routing on top caps the send at 99_600.
        assertEquals(99_600uL, SparkFees.sendableSats(100_000uL) - reserve)
    }

    @Test
    fun `an invoice is not sent again while its send is in flight`() = test {
        whenever(sparkService.getInfo()).thenReturn(info(10_000uL))
        whenever(sparkService.isConnected).thenReturn(true)
        val prepared = prepared(feeSats = 0uL)
        whenever { sparkService.prepareSend(any(), anyOrNull(), anyOrNull()) }.thenReturn(prepared)
        val sending = CompletableDeferred<Payment>()
        whenever { sparkService.send(any(), anyOrNull()) }.doSuspendableAnswer { sending.await() }
        val sut = createSut()

        val first = async { sut.payInvoice("lnbc1", 100uL) }
        runCurrent()
        val second = sut.payInvoice("lnbc1", 100uL)
        sending.complete(sentPayment(fees = 0))

        assertIs<PaymentPendingException>(second.exceptionOrNull())
        assertEquals("hash", first.await().getOrThrow())
        verify(sparkService, times(1)).send(any(), anyOrNull())
    }

    @Test
    fun `an invoice the paired watch has an open send of is pending and never sent`() = test {
        whenever(sparkService.getInfo()).thenReturn(info(10_000uL))
        whenever(sparkService.isConnected).thenReturn(true)
        val prepared = prepared(feeSats = 0uL)
        whenever { sparkService.prepareSend(any(), anyOrNull(), anyOrNull()) }.thenReturn(prepared)
        watchGuards.sends = listOf(open("hash-0", paymentHash = "HASH"))
        val sut = createSut()

        val error = sut.payInvoice("lnbc1", 100uL).exceptionOrNull()

        assertEquals("hash", assertIs<PaymentPendingException>(error).paymentHash)
        verify(sparkService, never()).send(any(), anyOrNull())
        assertTrue(cacheStore.data.first().sparkUncertainSends.isEmpty())
    }

    @Test
    fun `a watch send whose attempt spark lists failed holds nothing, and the next attempt goes out`() = test {
        whenever(sparkService.getInfo()).thenReturn(info(10_000uL))
        whenever(sparkService.isConnected).thenReturn(true)
        val prepared = prepared(feeSats = 0uL)
        whenever { sparkService.prepareSend(any(), anyOrNull(), anyOrNull()) }.thenReturn(prepared)
        val failed = sentPayment(fees = 0).copy(id = "hash-0", status = PaymentStatus.FAILED)
        whenever { sparkService.listPayments() }.thenReturn(listOf(failed))
        whenever { sparkService.send(any(), anyOrNull()) }.thenReturn(sentPayment(fees = 0).copy(id = "hash-1"))
        watchGuards.sends = listOf(open("hash-0"))
        val sut = createSut()

        assertEquals("hash", sut.payInvoice("lnbc1", 100uL).getOrThrow())

        verify(sparkService).send(any(), eq("hash-1"))
    }

    @Test
    fun `a watch send spark never listed stops holding the invoice five minutes after its start`() = test {
        whenever(sparkService.getInfo()).thenReturn(info(10_000uL))
        whenever(sparkService.isConnected).thenReturn(true)
        val prepared = prepared(feeSats = 0uL)
        whenever { sparkService.prepareSend(any(), anyOrNull(), anyOrNull()) }.thenReturn(prepared)
        whenever { sparkService.listPayments() }.thenReturn(emptyList())
        whenever { sparkService.send(any(), anyOrNull()) }.thenReturn(sentPayment(fees = 0))
        watchGuards.sends = listOf(open("hash-0"))
        val sut = createSut()

        now += (LinkGuards.OPEN_SEND_HOLD_SECS - 1).seconds
        assertIs<PaymentPendingException>(sut.payInvoice("lnbc1", 100uL).exceptionOrNull())
        verify(sparkService, never()).send(any(), anyOrNull())

        now += 1.seconds
        assertEquals("hash", sut.payInvoice("lnbc1", 100uL).getOrThrow())
    }

    @Test
    fun `a watch send of another invoice, or a watch list that cannot be read holds nothing`() = test {
        whenever(sparkService.getInfo()).thenReturn(info(10_000uL))
        whenever(sparkService.isConnected).thenReturn(true)
        val prepared = prepared(feeSats = 0uL)
        whenever { sparkService.prepareSend(any(), anyOrNull(), anyOrNull()) }.thenReturn(prepared)
        whenever { sparkService.send(any(), anyOrNull()) }.thenReturn(sentPayment(fees = 0))
        val sut = createSut()

        watchGuards.sends = listOf(open("other-0", paymentHash = "other"))
        assertEquals("hash", sut.payInvoice("lnbc1", 100uL).getOrThrow())

        watchGuards.sends = listOf(open("hash-0"))
        watchGuards.failure = IllegalStateException("disk")
        assertEquals("hash", sut.payInvoice("lnbc1", 100uL).getOrThrow())
    }

    @Test
    fun `the node does not pay an invoice the paired watch has an open send of`() = test {
        watchGuards.sends = listOf(open("hash-0", paymentHash = "HASH"))
        whenever(sparkService.isConnected).thenReturn(true)
        whenever { sparkService.listPayments() }.thenReturn(emptyList())
        val sut = createSut()
        sut.start(0).getOrThrow()

        assertEquals(EarlierSend.Pending("hash"), sut.earlierLightningSend("lnbc1280n1send", "hash"))

        // Spark lists another attempt failed, and its list may be unreadable: the watch's send still holds.
        val failed = sentPayment(fees = 0).copy(id = "other-0", status = PaymentStatus.FAILED)
        whenever { sparkService.listPayments() }.thenReturn(listOf(failed))
        assertEquals(EarlierSend.Pending("hash"), sut.earlierLightningSend("lnbc1280n1send", "hash"))
        whenever(sparkService.isConnected).thenReturn(false)
        assertEquals(EarlierSend.Pending("hash"), sut.earlierLightningSend("lnbc1280n1send", "hash"))
    }

    @Test
    fun `the node pays an invoice whose watch send spark lists failed, or that the watch is not paying`() = test {
        whenever(sparkService.isConnected).thenReturn(true)
        val failed = sentPayment(fees = 0).copy(id = "hash-0", status = PaymentStatus.FAILED)
        whenever { sparkService.listPayments() }.thenReturn(listOf(failed))
        val sut = createSut()
        sut.start(0).getOrThrow()

        watchGuards.sends = listOf(open("hash-0"))
        assertNull(sut.earlierLightningSend("lnbc1280n1send", "hash"))

        watchGuards.sends = listOf(open("other-0", paymentHash = "other"))
        assertNull(sut.earlierLightningSend("lnbc1280n1send", "hash"))
    }

    private fun open(key: String, paymentHash: String = "hash") =
        OpenSend(key, paymentHash = paymentHash, startedAtSecs = now.epochSeconds)

    @Test
    fun `an invoice spark already paid or is paying is not sent again`() = test {
        whenever(sparkService.getInfo()).thenReturn(info(10_000uL))
        whenever(sparkService.isConnected).thenReturn(true)
        val prepared = prepared(feeSats = 0uL)
        whenever { sparkService.prepareSend(any(), anyOrNull(), anyOrNull()) }.thenReturn(prepared)
        val sut = createSut()
        sut.start(0).getOrThrow()

        whenever { sparkService.listPayments() }
            .thenReturn(listOf(sentPayment(fees = 0).copy(status = PaymentStatus.PENDING)))
        assertIs<PaymentPendingException>(sut.payInvoice("lnbc1", 100uL).exceptionOrNull())

        whenever { sparkService.listPayments() }.thenReturn(listOf(sentPayment(fees = 0)))
        assertEquals("hash", sut.payInvoice("lnbc1", 100uL).getOrThrow())

        verify(sparkService, never()).send(any(), anyOrNull())
    }

    @Test
    fun `a withdrawal whose fee rose above the confirmed one or leaves dust never leaves`() = test {
        whenever(sparkService.isConnected).thenReturn(true)
        whenever { sparkService.getInfo() }.thenReturn(info(10_000uL))
        whenever { sparkService.prepareSend(any(), anyOrNull(), anyOrNull()) }
            .thenReturn(withdrawal(expiresAt = now.epochSeconds.toULong() + 600uL))
        val sut = createSut()

        assertIs<SparkError.WithdrawalFeeChanged>(sut.withdrawAll(ADDRESS, confirmedFeeSats = 499uL).exceptionOrNull())

        whenever { sparkService.getInfo() }.thenReturn(info(1_000uL))
        whenever { sparkService.prepareSend(any(), anyOrNull(), anyOrNull()) }
            .thenReturn(withdrawal(expiresAt = now.epochSeconds.toULong() + 600uL, amountSats = 1_000))
        assertIs<SparkError.WithdrawalTooSmall>(sut.estimateWithdrawAllFeeSats(ADDRESS).exceptionOrNull())
        verify(sparkService, never()).send(any(), anyOrNull())
    }

    @Test
    fun `a balance spark refuses to quote as below the minimum is too small to withdraw`() = test {
        whenever(sparkService.isConnected).thenReturn(true)
        whenever { sparkService.getInfo() }.thenReturn(info(500uL))
        // What the SDK answers when even its cheapest fee would leave dust.
        whenever { sparkService.prepareSend(any(), anyOrNull(), anyOrNull()) }.thenAnswer {
            throw SdkException.InvalidInput(
                "Amount is below the minimum of 330 sats required for this address after lowest fees of 1093 sats"
            )
        }
        val sut = createSut()

        assertIs<SparkError.WithdrawalTooSmall>(sut.estimateWithdrawAllFeeSats(ADDRESS).exceptionOrNull())
        assertIs<SparkError.WithdrawalTooSmall>(sut.withdrawAll(ADDRESS, confirmedFeeSats = 1_093uL).exceptionOrNull())

        whenever { sparkService.prepareSend(any(), anyOrNull(), anyOrNull()) }.thenAnswer {
            throw SdkException.InvalidInput("Invalid address: bad")
        }
        assertIs<SdkException.InvalidInput>(sut.estimateWithdrawAllFeeSats(ADDRESS).exceptionOrNull())
    }

    @Test
    fun `exit backup waits for spark's first sync`() = test {
        whenever(sparkService.isConnected).thenReturn(true)
        whenever { sparkService.exportExitState() }.thenReturn("state")
        whenever { sparkService.syncWallet() }.thenAnswer { throw SdkException.Generic("offline") }
        val sut = createSut()
        sut.start(0).getOrThrow()

        assertNull(sut.exitBackup().getOrThrow())

        sparkEvents.emit(SdkEvent.Synced)
        assertEquals("state", sut.exitBackup().getOrThrow()?.exitState)
    }

    @Test
    fun `a wipe deletes the exit record and the copies set aside for support`() = test {
        val file = File(Env.sparkExitRecordPath(0))
        SparkExitStore(file).save(SparkExitFixtures.record())
        SparkExitStore(file).setAside(42L)

        createSut().wipe(0).getOrThrow()

        assertFalse(file.exists())
        val copies = file.parentFile?.listFiles().orEmpty().filter { "unreadable" in it.name }
        assertTrue(copies.isEmpty(), "the wiped wallet's addresses and signed steps outlive the wipe")
    }

    @Test
    fun `wipe fails when spark storage is not deleted and clears what spark held`() = test {
        whenever(sparkService.isConnected).thenReturn(true)
        whenever { sparkService.getInfo() }.thenReturn(info(5_000uL))
        val sut = createSut()
        sut.start(0).getOrThrow()
        sut.onDepositBroadcast("txid", 50_000uL)
        whenever { sparkService.wipeStorage(0) }.thenAnswer { throw SdkException.Generic("busy") }

        assertIs<SdkException.Generic>(sut.wipe(0).exceptionOrNull())

        assertEquals(SparkState(isSupported = true), sut.state.value)
        assertTrue(sut.depositClaims.value.isEmpty())
    }

    @Test
    fun `can send leaves room for spark's service fee`() = test {
        whenever(sparkService.isConnected).thenReturn(true)
        whenever { sparkService.getInfo() }.thenReturn(info(100_000uL))
        val sut = createSut()
        sut.start(0).getOrThrow()

        assertEquals(99_750uL, sut.state.value.sendableSats)
        assertTrue(sut.canSend(99_750uL))
        assertFalse(sut.canSend(100_000uL))
    }

    @Test
    fun `sendable amount fits the fee beside it`() {
        for (balance in listOf(0uL, 1uL, 400uL, 401uL, 9_572uL, 100_000uL, 21_000_000uL)) {
            val sendable = SparkFees.sendableSats(balance)
            assertTrue(sendable + SparkFees.serviceFeeSats(sendable) <= balance, "$balance")
            assertTrue(sendable + 1uL + SparkFees.serviceFeeSats(sendable + 1uL) > balance, "$balance leaves room")
        }
    }

    @Test
    fun `an uncertain spark send is not failed while its resync never reaches spark`() = test {
        whenever(sparkService.isConnected).thenReturn(true)
        val prepared = prepared(feeSats = 0uL)
        whenever { sparkService.prepareSend(any(), anyOrNull(), anyOrNull()) }.thenReturn(prepared)
        whenever { sparkService.send(any(), anyOrNull()) }.thenAnswer { throw SdkException.Generic("timeout") }
        // The SDK reports a wallet sync that failed in its info, not by throwing.
        whenever { sparkService.getInfo() }.thenReturn(
            info(10_000uL).copy(lastSyncError = SyncError.Network("operators unreachable"), lastSyncedAt = 1uL)
        )
        val sut = createSut()
        val events = mutableListOf<Event>()
        backgroundScope.launch { sut.nodeEvents.collect { events += it } }
        runCurrent()

        assertIs<PaymentPendingException>(sut.payInvoice("lnbc1", 100uL).exceptionOrNull())
        advanceUntilIdle()

        assertTrue(events.none { it is Event.PaymentFailed }, "a send Spark may still finish was reported failed")
    }

    @Test
    fun `a first sync that fails leaves spark's payment list unread`() = test {
        whenever(sparkService.isSupported).thenReturn(true)
        whenever(sparkService.isConnected).thenReturn(true)
        whenever { sparkService.getInfo() }.thenReturn(
            info(0uL).copy(lastSyncError = SyncError.Network("operators unreachable"))
        )
        val sut = createSut()

        sut.start(0).getOrThrow()

        assertFalse(sut.canListPayments(), "a restored wallet's unsynced list was read as complete")
    }

    @Test
    fun `a synced event after a failed wallet sync leaves spark's payment list unread`() = test {
        whenever(sparkService.isConnected).thenReturn(true)
        whenever { sparkService.getInfo() }.thenReturn(
            info(0uL).copy(lastSyncError = SyncError.Network("operators unreachable"))
        )
        val sut = createSut()
        sut.start(0).getOrThrow()
        runCurrent()

        // Spark also reports Synced for a partial sync, or one it skipped, while its wallet sync still fails.
        sparkEvents.emit(SdkEvent.Synced)
        runCurrent()

        assertFalse(sut.canListPayments(), "a list no wallet sync filled was read as complete")
    }

    @Test
    fun `each sync that reached spark is counted`() = test {
        whenever(sparkService.isConnected).thenReturn(true)
        whenever { sparkService.getInfo() }.thenReturn(info(0uL).copy(lastSyncedAt = null))
        val sut = createSut()
        sut.start(0).getOrThrow()
        sparkEvents.emit(SdkEvent.Synced)
        runCurrent()
        assertEquals(0L, sut.syncs.value, "It never reached Spark")

        whenever { sparkService.getInfo() }.thenReturn(info(0uL))
        repeat(2) {
            sparkEvents.emit(SdkEvent.Synced)
            runCurrent()
        }
        assertEquals(2L, sut.syncs.value)
    }

    @Test
    fun `spark's figures count as read since its first sync only once a read after that succeeds`() = test {
        whenever(sparkService.isConnected).thenReturn(true)
        whenever { sparkService.getInfo() }.thenReturn(info(0uL).copy(lastSyncedAt = null))
        val sut = createSut()
        sut.start(0).getOrThrow()
        assertTrue(sut.state.value.isReady)
        assertFalse(sut.state.value.hasReadSinceSync)

        whenever { sparkService.getInfo() }.thenReturn(info(50_000uL))
        doSuspendableAnswer { error("deposits unavailable") }.whenever(sparkService).listUnclaimedDeposits()
        sparkEvents.emit(SdkEvent.Synced)
        runCurrent()
        assertTrue(sut.state.value.hasSynced)
        assertEquals(0uL, sut.state.value.balanceSats)
        assertFalse(sut.state.value.hasReadSinceSync)

        doSuspendableAnswer { emptyList<DepositInfo>() }.whenever(sparkService).listUnclaimedDeposits()
        sut.refreshState().getOrThrow()
        assertEquals(50_000uL, sut.state.value.balanceSats)
        assertTrue(sut.state.value.hasReadSinceSync)

        // A start whose own sync reached Spark reads them after it.
        assertTrue(createSut().apply { start(0).getOrThrow() }.state.value.hasReadSinceSync)
    }

    @Test
    fun `a read that began before spark's first sync isn't one since then, also when it ends later`() = test {
        whenever(sparkService.isConnected).thenReturn(true)
        whenever { sparkService.getInfo() }.thenReturn(info(0uL).copy(lastSyncedAt = null))
        val sut = createSut()
        sut.start(0).getOrThrow()
        val gates = List(2) { CompletableDeferred<Unit>() }
        var reads = 0
        doSuspendableAnswer {
            gates[reads++].await()
            emptyList<DepositInfo>()
        }.whenever(sparkService).listUnclaimedDeposits()

        val early = launch { sut.refreshState() }
        runCurrent()
        whenever { sparkService.getInfo() }.thenReturn(info(50_000uL))
        sparkEvents.emit(SdkEvent.Synced)
        gates[0].complete(Unit)
        early.join()
        assertTrue(sut.state.value.hasSynced)
        assertEquals(0uL, sut.state.value.balanceSats)
        assertFalse(sut.state.value.hasReadSinceSync)

        gates[1].complete(Unit)
        runCurrent()
        assertEquals(50_000uL, sut.state.value.balanceSats)
        assertTrue(sut.state.value.hasReadSinceSync)
    }

    @Test
    fun `spark's balance is current only once it was read after a sync since the app came back`() = test {
        whenever(sparkService.isConnected).thenReturn(true)
        val sut = createSut()
        fun synced(balanceSats: ULong) = info(balanceSats).copy(lastSyncedAt = now.epochSeconds.toULong())
        val before = synced(900uL)
        whenever { sparkService.getInfo() }.thenReturn(before)
        sut.expectSync()
        sut.start(0).getOrThrow()
        assertTrue(sut.state.value.isBalanceCurrent, "the start synced")

        // Spark tells only the second of its last sync.
        now += 100.milliseconds
        sut.expectSync()
        assertFalse(sut.state.value.isBalanceCurrent)
        val offline = SyncError.Network("operators unreachable")
        whenever { sparkService.getInfo() }.thenReturn(before.copy(lastSyncError = offline))
        sut.start(0).getOrThrow()
        assertFalse(sut.state.value.isBalanceCurrent, "it failed")
        whenever { sparkService.getInfo() }.thenReturn(before)
        sparkEvents.emit(SdkEvent.Synced)
        runCurrent()
        assertEquals(900uL, sut.state.value.balanceSats)
        assertTrue(sut.state.value.hasReadSinceSync)
        assertFalse(sut.state.value.isBalanceCurrent, "it was skipped")

        now += 1.seconds
        val after = synced(5_900uL)
        whenever { sparkService.getInfo() }.thenReturn(after)
        sparkEvents.emit(SdkEvent.Synced)
        runCurrent()
        assertEquals(5_900uL, sut.state.value.balanceSats)
        assertTrue(sut.state.value.isBalanceCurrent)

        whenever { sparkService.getInfo() }.thenReturn(after.copy(lastSyncError = offline))
        sut.refreshState().getOrThrow()
        assertFalse(sut.state.value.isBalanceCurrent, "a later sync failed")
        whenever { sparkService.getInfo() }.thenReturn(after)
        sut.refreshState().getOrThrow()
        assertTrue(sut.state.value.isBalanceCurrent)

        doSuspendableAnswer { error("deposits unavailable") }.whenever(sparkService).listUnclaimedDeposits()
        assertTrue(sut.refreshState().isFailure)
        assertFalse(sut.state.value.isBalanceCurrent, "a later read failed")
    }

    @Test
    fun `a read that began before the app came back doesn't make spark's balance current`() = test {
        whenever(sparkService.isConnected).thenReturn(true)
        fun synced(balanceSats: ULong) = info(balanceSats).copy(lastSyncedAt = now.epochSeconds.toULong())
        val before = synced(900uL)
        whenever { sparkService.getInfo() }.thenReturn(before)
        val sut = createSut()
        sut.start(0).getOrThrow()
        val gates = List(2) { CompletableDeferred<Unit>() }
        var reads = 0
        doSuspendableAnswer {
            gates[reads++].await()
            emptyList<DepositInfo>()
        }.whenever(sparkService).listUnclaimedDeposits()

        val early = launch { sut.refreshState() }
        runCurrent()
        now += 1.hours
        sut.expectSync()
        gates[0].complete(Unit)
        early.join()
        assertEquals(900uL, sut.state.value.balanceSats)
        assertFalse(sut.state.value.isBalanceCurrent)

        now += 1.seconds
        val after = synced(5_900uL)
        whenever { sparkService.getInfo() }.thenReturn(after)
        gates[1].complete(Unit)
        sparkEvents.emit(SdkEvent.Synced)
        runCurrent()
        assertEquals(5_900uL, sut.state.value.balanceSats)
        assertTrue(sut.state.value.isBalanceCurrent)
    }

    @Test
    fun `the first sync of a new connection counts also in the second the app was opened`() = test {
        whenever(sparkService.isConnected).thenReturn(true)
        val synced = info(900uL).copy(lastSyncedAt = now.epochSeconds.toULong())
        // One that ended in that second before the connection has the same time, and doesn't count.
        for ((before, isCurrent) in listOf(info(900uL) to true, synced to false)) {
            whenever { sparkService.getInfo() }.thenReturn(before)
            val ownSync = CompletableDeferred<Unit>()
            doSuspendableAnswer { ownSync.await() }.whenever(sparkService).syncWallet()
            val sut = createSut()
            sut.expectSync()
            val start = launch { sut.start(0) }
            runCurrent()
            assertFalse(sut.state.value.isBalanceCurrent)

            whenever { sparkService.getInfo() }.thenReturn(synced)
            sparkEvents.emit(SdkEvent.Synced)
            runCurrent()

            assertEquals(isCurrent, sut.state.value.isBalanceCurrent)
            ownSync.complete(Unit)
            start.join()
            assertTrue(sut.state.value.isBalanceCurrent)
        }
    }

    @Test
    fun `a balance that changed as spark was read isn't current`() = test {
        whenever(sparkService.isConnected).thenReturn(true)
        var balanceSats = 900uL
        whenever { sparkService.getInfo() }.thenAnswer { info(balanceSats) }
        val sut = createSut()
        sut.start(0).getOrThrow()
        assertTrue(sut.state.value.isBalanceCurrent)
        whenever { sparkService.listPayments() }.thenAnswer {
            balanceSats = 5_900uL
            listOf(depositPayment())
        }

        sut.refreshState().getOrThrow()
        assertEquals(900uL, sut.state.value.balanceSats)
        assertFalse(sut.state.value.isBalanceCurrent)

        sut.refreshState().getOrThrow()
        assertEquals(5_900uL, sut.state.value.balanceSats)
        assertTrue(sut.state.value.isBalanceCurrent)

        // A sync that failed meanwhile leaves the balance as it was.
        val offline = info(5_900uL).copy(lastSyncError = SyncError.Network("operators unreachable"))
        whenever { sparkService.getInfo() }.thenReturn(info(5_900uL), offline)
        sut.refreshState().getOrThrow()
        assertFalse(sut.state.value.isBalanceCurrent)
    }

    @Test
    fun `a claimed deposit leaves spark's balance unsettled until the sync that the claim asks for`() = test {
        whenever(sparkService.isConnected).thenReturn(true)
        whenever { sparkService.claimDeposit("txid", 0u, 500uL) }
            .thenReturn(ClaimDepositOutcome.Settled(depositPayment()))
        // Another output of the same transaction, which was claimed before.
        val other = depositPayment().copy(details = PaymentDetails.Deposit(txId = "txid", vout = 1u))
        whenever { sparkService.listPayments() }.thenReturn(listOf(other))
        val offer = SparkClaimOffer.Choice("txid", 0u, 500uL, 0u, 200uL, 3u)
        val sut = createSut()
        fun synced(balanceSats: ULong) = info(balanceSats).copy(lastSyncedAt = now.epochSeconds.toULong())
        val claims = mapOf<String, suspend () -> Unit>(
            "claimed by a sync" to { sparkEvents.emit(SdkEvent.ClaimedDeposits(listOf(waitingDeposit))) },
            "claimed by a sync that hasn't told of it yet" to { sut.refreshState().getOrThrow() },
            "claimed by the user" to { sut.claimEarly(offer).getOrThrow() },
            "listed as claimed before the balance has it" to {
                whenever { sparkService.listPayments() }.thenReturn(listOf(other, depositPayment()))
                sut.refreshState().getOrThrow()
            },
        )
        for ((name, claim) in claims) {
            val before = synced(900uL)
            whenever { sparkService.getInfo() }.thenReturn(before)
            listDeposit()
            sut.start(0).getOrThrow()
            assertEquals(50_000uL, sut.state.value.pendingDepositSats, name)
            assertTrue(sut.state.value.isBalanceCurrent, name)

            // A sync that began before the claim doesn't count.
            now += 1.seconds
            val during = synced(900uL)
            now += 1.seconds
            whenever { sparkService.listUnclaimedDeposits() }.thenReturn(emptyList())
            val ownSync = CompletableDeferred<Unit>()
            var ownSyncs = 0
            doSuspendableAnswer {
                ownSyncs++
                ownSync.await()
            }.whenever(sparkService).syncWallet()
            claim()
            whenever { sparkService.getInfo() }.thenReturn(during)
            sparkEvents.emit(SdkEvent.Synced)
            runCurrent()
            assertEquals(0uL, sut.state.value.pendingDepositSats, name)
            assertFalse(sut.state.value.isBalanceSettled, name)

            // Asked for in the second of the claim, which counts all the same.
            val after = synced(50_900uL)
            whenever { sparkService.getInfo() }.thenReturn(after)
            ownSync.complete(Unit)
            runCurrent()
            assertEquals(50_900uL, sut.state.value.balanceSats, name)
            assertTrue(sut.state.value.isBalanceSettled, name)
            // The user's claim can only be on its way as it is answered, so its deposit gets another one.
            assertEquals(if (name == "claimed by the user") 2 else 1, ownSyncs, name)
        }
    }

    @Test
    fun `a sync under way as a deposit is claimed doesn't settle spark's balance`() = test {
        whenever(sparkService.isConnected).thenReturn(true)
        whenever { sparkService.claimDeposit("txid", 0u, 500uL) }.thenReturn(ClaimDepositOutcome.Submitted)
        val sut = createSut()
        val underWay = mapOf<String, suspend () -> Unit>(
            "for the app's return" to {
                sut.expectSync()
                launch { sut.start(0) }
            },
            "for another deposit's claim" to {
                sparkEvents.emit(SdkEvent.ClaimedDeposits(listOf(waitingDeposit.copy(vout = 1u))))
            },
            "for its own claim, which was only submitted" to {
                sut.claimEarly(SparkClaimOffer.Choice("txid", 0u, 500uL, 0u, 200uL, 3u)).getOrThrow()
            },
        )
        for ((name, sync) in underWay) {
            whenever { sparkService.getInfo() }.thenReturn(info(900uL))
            listDeposit()
            doSuspendableAnswer { }.whenever(sparkService).syncWallet()
            sut.start(0).getOrThrow()
            val syncs = List(2) { CompletableDeferred<Unit>() }
            var asked = 0
            doSuspendableAnswer { syncs[asked++].await() }.whenever(sparkService).syncWallet()
            sync()
            runCurrent()
            assertEquals(1, asked, name)

            // Spark hasn't told of the claim yet.
            whenever { sparkService.listUnclaimedDeposits() }.thenReturn(emptyList())
            sut.refreshState().getOrThrow()
            syncs[0].complete(Unit)
            runCurrent()
            assertFalse(sut.state.value.isBalanceSettled, name)

            whenever { sparkService.getInfo() }.thenReturn(info(50_900uL))
            syncs[1].complete(Unit)
            runCurrent()
            assertEquals(50_900uL, sut.state.value.balanceSats, name)
            assertTrue(sut.state.value.isBalanceSettled, name)
        }
    }

    @Test
    fun `a claimed deposit that only the look-up for its offer listed gets another sync too`() = test {
        whenever(sparkService.isConnected).thenReturn(true)
        whenever { sparkService.getInfo() }.thenReturn(info(900uL))
        whenever { sparkService.fetchClaimQuote("txid", 0u) }.thenReturn(quote(earlyFee = 500uL))
        whenever { sparkService.claimDeposit("txid", 0u, 500uL) }.thenReturn(ClaimDepositOutcome.Submitted)
        val sut = createSut()
        sut.start(0).getOrThrow()
        listDeposit()
        val offer = assertIs<SparkClaimOffer.Choice>(sut.depositClaimOffer("txid").getOrThrow())
        val syncs = List(3) { CompletableDeferred<Unit>() }
        var asked = 0
        doSuspendableAnswer { syncs[asked++].await() }.whenever(sparkService).syncWallet()

        // Its payment is there before the balance has it.
        whenever { sparkService.listUnclaimedDeposits() }.thenReturn(emptyList())
        whenever { sparkService.listPayments() }.thenReturn(listOf(depositPayment()))
        sut.claimEarly(offer).getOrThrow()
        syncs[0].complete(Unit)
        runCurrent()
        assertFalse(sut.state.value.isBalanceSettled)

        whenever { sparkService.getInfo() }.thenReturn(info(50_900uL))
        syncs[1].complete(Unit)
        runCurrent()
        assertEquals(50_900uL, sut.state.value.balanceSats)
        assertTrue(sut.state.value.isBalanceSettled)

        // A refresh that sees the payment first ends the claim's own work.
        whenever { sparkService.listPayments() }.thenReturn(emptyList())
        sut.refreshState().getOrThrow()
        whenever { sparkService.claimDeposit("txid", 0u, 500uL) }.doSuspendableAnswer {
            whenever { sparkService.listPayments() }.thenReturn(listOf(depositPayment()))
            sut.refreshState().getOrThrow()
            throw CancellationException("Claimed")
        }
        assertFailsWith<CancellationException> { sut.claimEarly(offer) }
        runCurrent()
        assertFalse(sut.state.value.isBalanceSettled)
        syncs[2].complete(Unit)
        runCurrent()
        assertTrue(sut.state.value.isBalanceSettled)
    }

    @Test
    fun `an early claim that is only submitted leaves spark's balance unsettled until its payment is there`() = test {
        whenever(sparkService.isConnected).thenReturn(true)
        whenever { sparkService.getInfo() }.thenReturn(info(900uL))
        whenever { sparkService.claimDeposit("txid", 0u, 500uL) }.thenReturn(ClaimDepositOutcome.Submitted)
        listDeposit()
        val sut = createSut()
        sut.start(0).getOrThrow()

        // Spark still lists such a deposit, also after the sync that the claim asks for.
        sut.claimEarly(SparkClaimOffer.Choice("txid", 0u, 500uL, 0u, 200uL, 3u)).getOrThrow()
        runCurrent()
        assertTrue(sut.state.value.isBalanceCurrent)
        assertFalse(sut.state.value.isBalanceSettled)

        val payment = depositPayment()
        for ((status, balanceSats) in listOf(PaymentStatus.PENDING to 900uL, PaymentStatus.COMPLETED to 50_900uL)) {
            whenever { sparkService.getInfo() }.thenReturn(info(balanceSats))
            whenever { sparkService.listPayments() }.thenReturn(listOf(payment.copy(status = status)))
            sut.refreshState().getOrThrow()
            runCurrent()
            assertEquals(balanceSats, sut.state.value.balanceSats)
            assertEquals(status == PaymentStatus.COMPLETED, sut.state.value.isBalanceSettled, "$status")
        }
    }

    @Test
    fun `a claimed deposit asks for one sync, and for none while spark can't be read`() = test {
        whenever(sparkService.isConnected).thenReturn(true)
        whenever { sparkService.getInfo() }.thenReturn(info(900uL))
        listDeposit()
        val sut = createSut()
        sut.start(0).getOrThrow()
        var syncs = 0
        doSuspendableAnswer { check(++syncs < 3) { "Asked again and again" } }.whenever(sparkService).syncWallet()
        whenever { sparkService.listUnclaimedDeposits() }.thenReturn(emptyList())
        whenever(cacheStore.data).thenReturn(flow { throw IOException("locked") })

        assertTrue(sut.refreshState().isFailure)
        runCurrent()
        assertEquals(0, syncs)

        whenever(cacheStore.data).thenReturn(cacheData)
        sut.refreshState().getOrThrow()
        runCurrent()
        assertEquals(1, syncs)
        assertTrue(sut.state.value.isBalanceSettled)
    }

    @Test
    fun `the end of an exit makes spark's balance current also when its first sync isn't heard`() = test {
        whenever(sparkService.isConnected).thenReturn(true)
        whenever { sparkService.getInfo() }.thenReturn(info(900uL))
        val sut = createSut()
        sut.setExiting(true).getOrThrow()

        var reads = 0
        doSuspendableAnswer {
            check(++reads > 1) { "The first read fails" }
            emptyList<DepositInfo>()
        }.whenever(sparkService).listUnclaimedDeposits()
        sut.setExiting(false)
        runCurrent()

        assertTrue(sut.state.value.isBalanceCurrent)
    }

    @Test
    fun `a synced event before any wallet sync succeeded leaves spark's payment list unread`() = test {
        whenever(sparkService.isConnected).thenReturn(true)
        // After a connect the SDK reports no sync error until a sync ends, and no sync time until one succeeds.
        whenever { sparkService.getInfo() }.thenReturn(info(0uL).copy(lastSyncedAt = null))
        val sut = createSut()

        sut.start(0).getOrThrow()
        sparkEvents.emit(SdkEvent.Synced)
        runCurrent()

        assertFalse(sut.canListPayments(), "a list no wallet sync filled was read as complete")
    }

    @Test
    fun `an uncertain spark send keeps holding the node off while spark can't resync`() = test {
        whenever(sparkService.getInfo()).thenReturn(info(10_000uL))
        whenever(sparkService.isSupported).thenReturn(true)
        whenever(sparkService.isConnected).thenReturn(true)
        val prepared = prepared(feeSats = 0uL)
        whenever { sparkService.prepareSend(any(), anyOrNull(), anyOrNull()) }.thenReturn(prepared)
        whenever { sparkService.send(any(), anyOrNull()) }.thenAnswer { throw SdkException.Generic("timeout") }
        val sut = createSut()
        sut.start(0).getOrThrow()
        // From here every resync fails, so Spark's list stays as it was before the send.
        whenever { sparkService.syncWallet() }.thenAnswer { throw SdkException.Generic("operators unreachable") }

        assertIs<PaymentPendingException>(sut.payInvoice("lnbc1", 100uL).exceptionOrNull())
        advanceUntilIdle()

        assertEquals(EarlierSend.Pending("hash"), sut.earlierLightningSend("lnbc1", "hash"))
    }

    @Test
    fun `a retry of an uncertain spark send is refused, not sent again`() = test {
        whenever(sparkService.getInfo()).thenReturn(info(10_000uL))
        whenever(sparkService.isConnected).thenReturn(true)
        val prepared = prepared(feeSats = 0uL)
        whenever { sparkService.prepareSend(any(), anyOrNull(), anyOrNull()) }.thenReturn(prepared)
        whenever { sparkService.send(any(), anyOrNull()) }.thenAnswer { throw SdkException.Generic("timeout") }
        val sut = createSut()
        sut.start(0).getOrThrow()
        whenever { sparkService.syncWallet() }.thenAnswer { throw SdkException.Generic("operators unreachable") }
        assertIs<PaymentPendingException>(sut.payInvoice("lnbc1", 100uL).exceptionOrNull())
        advanceUntilIdle()

        assertIs<PaymentPendingException>(sut.payInvoice("lnbc1", 100uL).exceptionOrNull())

        // Spark makes a new transfer for each send call, so a second one may pay the invoice again.
        verify(sparkService, times(1)).send(any(), anyOrNull())
    }

    @Test
    fun `a retry of an uncertain spark send is refused while spark has never synced`() = test {
        whenever(sparkService.isConnected).thenReturn(true)
        // No wallet sync has succeeded yet, so Spark's list can't be read.
        whenever { sparkService.getInfo() }.thenReturn(info(10_000uL).copy(lastSyncedAt = null))
        val prepared = prepared(feeSats = 0uL)
        whenever { sparkService.prepareSend(any(), anyOrNull(), anyOrNull()) }.thenReturn(prepared)
        whenever { sparkService.send(any(), anyOrNull()) }.thenAnswer { throw SdkException.Generic("timeout") }
        val sut = createSut()
        sut.start(0).getOrThrow()
        assertIs<PaymentPendingException>(sut.payInvoice("lnbc1", 100uL).exceptionOrNull())
        advanceUntilIdle()

        assertIs<PaymentPendingException>(sut.payInvoice("lnbc1", 100uL).exceptionOrNull())

        verify(sparkService, times(1)).send(any(), anyOrNull())
    }

    @Test
    fun `a retry of a spark send kept from before a restart is refused while its first sync fails`() = test {
        cacheData.value = AppCacheData(
            sparkSendHashes = listOf("hash"),
            sparkSendExpiries = mapOf("hash" to now.epochSeconds + 3_600),
        )
        whenever(sparkService.isConnected).thenReturn(true)
        whenever { sparkService.getInfo() }.thenReturn(
            info(10_000uL).copy(lastSyncError = SyncError.Network("operators unreachable"))
        )
        val prepared = prepared(feeSats = 0uL)
        whenever { sparkService.prepareSend(any(), anyOrNull(), anyOrNull()) }.thenReturn(prepared)
        whenever { sparkService.send(any(), anyOrNull()) }.thenAnswer { throw SdkException.Generic("timeout") }
        val sut = createSut()
        sut.start(0).getOrThrow()

        assertIs<PaymentPendingException>(sut.payInvoice("lnbc1", 100uL).exceptionOrNull())

        // Spark makes a new transfer for each send call, so the retry would pay the invoice again.
        verify(sparkService, never()).send(any(), anyOrNull())
    }

    @Test
    fun `an unlisted spark send kept from before a restart reads as pending until its invoice expires`() = test {
        cacheData.value = AppCacheData(
            sparkSendHashes = listOf("hash", "expired"),
            sparkSendExpiries = mapOf("hash" to now.epochSeconds + 3_600, "expired" to now.epochSeconds - 1),
        )
        whenever(sparkService.isConnected).thenReturn(true)
        val sut = createSut()

        sut.start(0).getOrThrow()

        // Paykit reads a missing send as never made, so it would drop the proof of one Spark can still resume.
        assertEquals(SparkLightningSend.Found(PaymentStatus.PENDING, null), sut.lightningSend("hash"))
        assertEquals(SparkLightningSend.NotFound, sut.lightningSend("expired"))
    }

    @Test
    fun `a failed early claim is a failure the claim follower keeps going on`() = test {
        whenever { sparkService.claimDeposit("txid", 0u, 300uL) }
            .thenAnswer { throw SdkException.Generic("operators unreachable") }
        val choice = SparkClaimOffer.Choice("txid", 0u, earlyFeeSats = 300uL, 0u, 198uL, 3u)

        val result = runCatching { createSut().claimEarly(choice) }

        assertTrue(result.getOrThrow().isFailure, "a failed early claim threw instead of failing")
    }

    @Test
    fun `a spark send whose deadline passes before it goes out is not sent`() = test {
        whenever(sparkService.getInfo()).thenReturn(info(10_000uL))
        whenever(sparkService.isConnected).thenReturn(true)
        val prepared = prepared(feeSats = 0uL)
        whenever { sparkService.prepareSend(any(), anyOrNull(), anyOrNull()) }.thenReturn(prepared)
        whenever { sparkService.send(any(), anyOrNull()) }.thenReturn(sentPayment(fees = 0))
        val deadline = now + 1.seconds
        val sut = createSut()

        // The caller's last check before the send can wait past the deadline, as Paykit's does on its lock.
        val result = sut.payInvoice("lnbc1", 100uL, deadline, null) {
            now = deadline + 1.seconds
            true
        }

        assertIs<ServiceError.PaymentDeadlineExpired>(result.exceptionOrNull())
        verify(sparkService, never()).send(any(), anyOrNull())
    }

    @Test
    fun `a spark send whose deadline passes while its uncertainty is written never leaves`() = test {
        whenever(sparkService.getInfo()).thenReturn(info(10_000uL))
        whenever(sparkService.isConnected).thenReturn(true)
        val prepared = prepared(feeSats = 0uL)
        whenever { sparkService.prepareSend(any(), anyOrNull(), anyOrNull()) }.thenReturn(prepared)
        whenever { sparkService.send(any(), anyOrNull()) }.thenReturn(sentPayment(fees = 0))
        val deadline = now + 1.seconds
        whenever { cacheStore.addSparkUncertainSend(any(), any(), any()) }.thenAnswer {
            now = deadline + 1.seconds
            Unit
        }
        val sut = createSut()

        val result = sut.payInvoice("lnbc1", 100uL, deadline, null) { true }

        assertIs<ServiceError.PaymentDeadlineExpired>(result.exceptionOrNull())
        verify(sparkService, never()).send(any(), anyOrNull())
        verifyBlocking(cacheStore) { dropSparkUnsentSend("hash", true, null) }
    }

    @Test
    fun `a spark send whose authorization lapses while its uncertainty is written never leaves`() = test {
        whenever(sparkService.getInfo()).thenReturn(info(10_000uL))
        whenever(sparkService.isConnected).thenReturn(true)
        val prepared = prepared(feeSats = 0uL)
        whenever(sparkService.prepareSend(any(), anyOrNull(), anyOrNull())).thenReturn(prepared)
        whenever(sparkService.send(any(), anyOrNull())).thenReturn(sentPayment(fees = 0))
        var isAuthorized = true
        whenever(cacheStore.addSparkUncertainSend(any(), any(), any())).thenAnswer {
            isAuthorized = false
            Unit
        }
        val sut = createSut()

        val result = sut.payInvoice("lnbc1", 100uL, null, null) { isAuthorized }

        assertIs<ServiceError.PaymentStoppedAtSubmission>(result.exceptionOrNull())
        verify(sparkService, never()).send(any(), anyOrNull())
        verifyBlocking(cacheStore) { dropSparkUnsentSend("hash", true, null) }
    }

    @Test
    fun `a spark send refused at submission stays refused when its cleanup fails`() = test {
        whenever(sparkService.getInfo()).thenReturn(info(10_000uL))
        whenever(sparkService.isConnected).thenReturn(true)
        val prepared = prepared(feeSats = 0uL)
        whenever(sparkService.prepareSend(any(), anyOrNull(), anyOrNull())).thenReturn(prepared)
        var isAuthorized = true
        whenever(cacheStore.addSparkUncertainSend(any(), any(), any())).thenAnswer {
            isAuthorized = false
            Unit
        }
        val diskFull = IllegalStateException("disk full")
        whenever(cacheStore.dropSparkUnsentSend(any(), any(), anyOrNull())).thenAnswer { throw diskFull }
        val sut = createSut()

        val result = sut.payInvoice("lnbc1", 100uL, null, null) { isAuthorized }

        assertIs<ServiceError.PaymentStoppedAtSubmission>(result.exceptionOrNull())
        verify(sparkService, never()).send(any(), anyOrNull())
    }

    @Test
    fun `an older failed row never ends an uncertain spark send while spark can't resync`() = test {
        whenever(sparkService.isSupported).thenReturn(true)
        whenever(sparkService.isConnected).thenReturn(true)
        val prepared = prepared(feeSats = 0uL)
        whenever { sparkService.prepareSend(any(), anyOrNull(), anyOrNull()) }.thenReturn(prepared)
        whenever { sparkService.send(any(), anyOrNull()) }.thenAnswer { throw SdkException.Generic("timeout") }
        val sut = createSut()
        sut.start(0).getOrThrow()
        val events = mutableListOf<Event>()
        backgroundScope.launch { sut.nodeEvents.collect { events += it } }
        runCurrent()
        // An earlier attempt of the invoice failed, and from here every wallet sync fails without throwing.
        whenever { sparkService.listPayments() }
            .thenReturn(listOf(sentPayment(fees = 0).copy(status = PaymentStatus.FAILED)))
        whenever { sparkService.getInfo() }.thenReturn(
            info(10_000uL).copy(lastSyncError = SyncError.Network("operators unreachable"), lastSyncedAt = 1uL)
        )

        assertIs<PaymentPendingException>(sut.payInvoice("lnbc1", 100uL).exceptionOrNull())
        advanceUntilIdle()

        assertTrue(events.none { it is Event.PaymentFailed }, "an older failure ended a send Spark may finish")
        assertEquals(EarlierSend.Pending("hash"), sut.earlierLightningSend("lnbc1", "hash"))
    }

    @Test
    fun `a failure spark reports during a send call is no settled send event`() = test {
        whenever(sparkService.isSupported).thenReturn(true)
        whenever(sparkService.isConnected).thenReturn(true)
        whenever(sparkService.getInfo()).thenReturn(info(10_000uL).copy(lastSyncedAt = now.epochSeconds.toULong()))
        var listed = emptyList<Payment>()
        whenever(sparkService.listPayments()).thenAnswer { listed }
        val prepared = unexpiredPrepared()
        whenever(sparkService.prepareSend(any(), anyOrNull(), anyOrNull())).thenReturn(prepared)
        val failed = sentPayment(fees = 0).copy(status = PaymentStatus.FAILED, timestamp = now.epochSeconds.toULong())
        // An earlier attempt the pre-send list left out fails while the retry's send call runs.
        whenever { sparkService.send(any(), anyOrNull()) }.doSuspendableAnswer {
            listed = listOf(failed)
            awaitCancellation()
        }
        val sut = createSut()
        sut.start(0).getOrThrow()
        runCurrent()
        backgroundScope.launch { sut.payInvoice("lnbc1", 100uL) }
        advanceUntilIdle()

        assertNull(sut.settledSendEvent("hash"), "a failure seen during the call settled the send")
    }

    @Test
    fun `a failure listed while a spark send is in doubt is no settled send event`() = test {
        whenever(sparkService.isConnected).thenReturn(true)
        whenever(sparkService.getInfo()).thenReturn(info(10_000uL).copy(lastSyncedAt = now.epochSeconds.toULong()))
        val prepared = prepared(feeSats = 0uL)
        whenever { sparkService.prepareSend(any(), anyOrNull(), anyOrNull()) }.thenReturn(prepared)
        whenever { sparkService.send(any(), anyOrNull()) }.thenAnswer { throw SdkException.Generic("timeout") }
        val sut = createSut()
        sut.start(0).getOrThrow()
        assertIs<PaymentPendingException>(sut.payInvoice("lnbc1", 100uL).exceptionOrNull())
        advanceUntilIdle()
        // An earlier attempt on the invoice, or the doubtful send itself, shows as failed.
        val failed = sentPayment(fees = 0).copy(status = PaymentStatus.FAILED)
        whenever(sparkService.listPayments()).thenReturn(listOf(failed))

        assertNull(sut.settledSendEvent("hash"), "a send in doubt settled as failed")
    }

    @Test
    fun `an earlier attempt's late failure event leaves a spark send in doubt pending`() = test {
        whenever(sparkService.isSupported).thenReturn(true)
        whenever(sparkService.isConnected).thenReturn(true)
        whenever(sparkService.getInfo()).thenReturn(info(10_000uL).copy(lastSyncedAt = now.epochSeconds.toULong()))
        val prepared = unexpiredPrepared()
        whenever(sparkService.prepareSend(any(), anyOrNull(), anyOrNull())).thenReturn(prepared)
        whenever(sparkService.send(any(), anyOrNull())).thenAnswer { throw SdkException.Generic("timeout") }
        val sut = createSut()
        sut.start(0).getOrThrow()
        val events = mutableListOf<Event>()
        backgroundScope.launch { sut.nodeEvents.collect { events += it } }
        assertIs<PaymentPendingException>(sut.payInvoice("lnbc1", 100uL).exceptionOrNull())
        advanceUntilIdle()
        clearInvocations(activityRepo)

        val earlier = sentPayment(fees = 0).copy(id = "earlier", status = PaymentStatus.FAILED, timestamp = 1uL)
        whenever(sparkService.listPayments()).thenReturn(listOf(earlier))
        sparkEvents.emit(SdkEvent.PaymentFailed(earlier))
        advanceUntilIdle()

        assertEquals(EarlierSend.Pending("hash"), sut.earlierLightningSend("lnbc1", "hash"))
        assertIs<PaymentPendingException>(sut.payInvoice("lnbc1", 100uL).exceptionOrNull())
        verify(sparkService, times(1)).send(any(), anyOrNull())
        assertTrue(events.none { it is Event.PaymentFailed }, "a send Spark may still finish was reported failed")
        verify(activityRepo, never()).upsertActivity(
            argThat { this is Activity.Lightning && v1.status == PaymentState.FAILED }
        )
    }

    @Test
    fun `an earlier attempt's late failure event leaves a retry spark took pending`() = test {
        whenever(sparkService.isSupported).thenReturn(true)
        whenever(sparkService.isConnected).thenReturn(true)
        whenever(sparkService.getInfo()).thenReturn(info(10_000uL).copy(lastSyncedAt = now.epochSeconds.toULong()))
        val prepared = unexpiredPrepared()
        whenever(sparkService.prepareSend(any(), anyOrNull(), anyOrNull())).thenReturn(prepared)
        val retry = sentPayment(fees = 0).copy(id = "retry", status = PaymentStatus.PENDING, timestamp = 5uL)
        whenever(sparkService.send(any(), anyOrNull())).thenReturn(retry)
        val sut = createSut()
        sut.start(0).getOrThrow()
        val events = mutableListOf<Event>()
        backgroundScope.launch { sut.nodeEvents.collect { events += it } }
        sut.payInvoice("lnbc1", 100uL)
        advanceUntilIdle()
        clearInvocations(activityRepo)

        val earlier = sentPayment(fees = 0).copy(id = "earlier", status = PaymentStatus.FAILED, timestamp = 1uL)
        whenever(sparkService.listPayments()).thenReturn(listOf(retry, earlier))
        sparkEvents.emit(SdkEvent.PaymentFailed(earlier))
        advanceUntilIdle()

        assertTrue(events.none { it is Event.PaymentFailed }, "an earlier attempt's failure failed the retry")
        verify(activityRepo, never()).upsertActivity(
            argThat { this is Activity.Lightning && v1.status == PaymentState.FAILED }
        )
        assertEquals(EarlierSend.Pending("hash"), sut.earlierLightningSend("lnbc1", "hash"))
    }

    @Test
    fun `a retry spark took stays held while spark lists only an earlier attempt's failure`() = test {
        whenever(sparkService.isSupported).thenReturn(true)
        whenever(sparkService.isConnected).thenReturn(true)
        whenever(sparkService.getInfo()).thenReturn(info(10_000uL).copy(lastSyncedAt = now.epochSeconds.toULong()))
        val prepared = unexpiredPrepared()
        whenever(sparkService.prepareSend(any(), anyOrNull(), anyOrNull())).thenReturn(prepared)
        val taken = sentPayment(fees = 0).copy(status = PaymentStatus.PENDING, timestamp = now.epochSeconds.toULong())
        whenever(sparkService.send(any(), anyOrNull())).thenAnswer { taken.copy(id = it.getArgument(1)) }
        val sut = createSut()
        sut.start(0).getOrThrow()
        val events = mutableListOf<Event>()
        backgroundScope.launch { sut.nodeEvents.collect { events += it } }
        sut.payInvoice("lnbc1", 100uL)
        advanceUntilIdle()

        // Spark's list doesn't show the send it took yet, only an earlier attempt's failure it hadn't listed before,
        // as from another device, dated within seconds of the retry.
        val earlier = sentPayment(fees = 0).copy(
            id = "earlier",
            status = PaymentStatus.FAILED,
            timestamp = now.epochSeconds.toULong() - 5uL,
        )
        whenever(sparkService.listPayments()).thenReturn(listOf(earlier))
        sparkEvents.emit(SdkEvent.Synced)
        sparkEvents.emit(SdkEvent.PaymentFailed(earlier))
        advanceUntilIdle()

        assertTrue(events.none { it is Event.PaymentFailed }, "another attempt's failure reached the retry's screen")

        assertEquals(EarlierSend.Pending("hash"), sut.earlierLightningSend("lnbc1", "hash"))
        assertIs<PaymentPendingException>(sut.payInvoice("lnbc1", 100uL).exceptionOrNull())
        verify(sparkService, times(1)).send(any(), anyOrNull())
    }

    @Test
    fun `a spark retry whose success ends its hold while spark's list is read reads as paid`() = test {
        whenever(sparkService.isSupported).thenReturn(true)
        whenever(sparkService.isConnected).thenReturn(true)
        whenever(sparkService.getInfo()).thenReturn(info(10_000uL).copy(lastSyncedAt = now.epochSeconds.toULong()))
        val prepared = unexpiredPrepared()
        whenever(sparkService.prepareSend(any(), anyOrNull(), anyOrNull())).thenReturn(prepared)
        val taken = sentPayment(fees = 0).copy(id = "retry", status = PaymentStatus.PENDING, timestamp = 5uL)
        whenever(sparkService.send(any(), anyOrNull())).thenReturn(taken)
        val earlier = sentPayment(fees = 0).copy(id = "earlier", status = PaymentStatus.FAILED, timestamp = 1uL)
        whenever(sparkService.listPayments()).thenReturn(listOf(earlier))
        val sut = createSut()
        sut.start(0).getOrThrow()
        sut.payInvoice("lnbc1", 100uL)
        advanceUntilIdle()
        assertEquals(SparkLightningSend.Found(PaymentStatus.PENDING, null), sut.lightningSend("hash"))

        // The retry's success event ends its hold while the list is read, and the list lists only the earlier failure.
        stubListEndingHoldWithSuccess(taken.copy(status = PaymentStatus.COMPLETED), earlier)

        val send = sut.lightningSend("hash")

        assertEquals(SparkLightningSend.Found(PaymentStatus.COMPLETED, "preimage", 5uL), send)
    }

    @Test
    fun `a spark retry whose success ends its hold while spark's list is read settles as paid`() = test {
        whenever(sparkService.isSupported).thenReturn(true)
        whenever(sparkService.isConnected).thenReturn(true)
        whenever(sparkService.getInfo()).thenReturn(info(10_000uL).copy(lastSyncedAt = now.epochSeconds.toULong()))
        val prepared = unexpiredPrepared()
        whenever(sparkService.prepareSend(any(), anyOrNull(), anyOrNull())).thenReturn(prepared)
        val taken = sentPayment(fees = 0).copy(id = "retry", status = PaymentStatus.PENDING, timestamp = 5uL)
        whenever(sparkService.send(any(), anyOrNull())).thenReturn(taken)
        val earlier = sentPayment(fees = 0).copy(id = "earlier", status = PaymentStatus.FAILED, timestamp = 1uL)
        whenever(sparkService.listPayments()).thenReturn(listOf(earlier))
        val sut = createSut()
        sut.start(0).getOrThrow()
        sut.payInvoice("lnbc1", 100uL)
        advanceUntilIdle()
        assertNull(sut.settledSendEvent("hash"))

        // The retry's success event ends its hold while the list is read, and the list lists only the earlier failure.
        stubListEndingHoldWithSuccess(taken.copy(status = PaymentStatus.COMPLETED), earlier)

        assertIs<Event.PaymentSuccessful>(sut.settledSendEvent("hash"))
    }

    @Test
    fun `a spark retry that goes out and is paid while spark's list is read settles as paid`() = test {
        whenever(sparkService.isSupported).thenReturn(true)
        whenever(sparkService.isConnected).thenReturn(true)
        whenever(sparkService.getInfo()).thenReturn(info(10_000uL).copy(lastSyncedAt = now.epochSeconds.toULong()))
        val prepared = unexpiredPrepared()
        whenever(sparkService.prepareSend(any(), anyOrNull(), anyOrNull())).thenReturn(prepared)
        whenever(sparkService.send(any(), anyOrNull())).thenReturn(sentPayment(fees = 0).copy(id = "retry"))
        val earlier = sentPayment(fees = 0).copy(id = "earlier", status = PaymentStatus.FAILED, timestamp = 1uL)
        whenever(sparkService.listPayments()).thenReturn(listOf(earlier))
        val sut = createSut()
        sut.start(0).getOrThrow()
        val listRead = CompletableDeferred<Unit>()
        var isLookUp = true
        whenever { sparkService.listPayments() }.doSuspendableAnswer {
            if (isLookUp) {
                isLookUp = false
                listRead.await()
            }
            listOf(earlier)
        }

        val settled = async { sut.settledSendEvent("hash") }
        runCurrent()
        assertFalse(isLookUp)
        assertEquals("hash", sut.payInvoice("lnbc1", 100uL).getOrThrow())
        listRead.complete(Unit)

        assertIs<Event.PaymentSuccessful>(settled.await())
    }

    @Test
    fun `a send that spark returned as paid settles at once, whatever its list still shows`() = test {
        whenever(sparkService.isSupported).thenReturn(true)
        whenever(sparkService.isConnected).thenReturn(true)
        whenever(sparkService.getInfo()).thenReturn(info(10_000uL).copy(lastSyncedAt = now.epochSeconds.toULong()))
        val prepared = unexpiredPrepared()
        whenever(sparkService.prepareSend(any(), anyOrNull(), anyOrNull())).thenReturn(prepared)
        val paid = sentPayment(fees = 3).copy(id = "retry", timestamp = 5uL)
        whenever(sparkService.send(any(), anyOrNull())).thenReturn(paid)
        val earlier = sentPayment(fees = 0).copy(id = "earlier", status = PaymentStatus.FAILED, timestamp = 1uL)
        whenever(sparkService.listPayments()).thenReturn(listOf(earlier))
        val sut = createSut()
        sut.start(0).getOrThrow()
        assertIs<Event.PaymentFailed>(sut.settledSendEvent("hash"))
        assertFalse(sut.isToldPaid("hash"))

        assertEquals("hash", sut.payInvoice("lnbc1", 100uL).getOrThrow())
        val success = Event.PaymentSuccessful("hash", "hash", "preimage", 3_000uL)
        assertTrue(sut.isToldPaid("hash"))
        assertEquals<Event?>(success, sut.settledSendEvent("hash"))
        whenever(sparkService.isConnected).thenReturn(false)
        assertEquals<Event?>(success, sut.settledSendEvent("hash"), "Spark isn't connected")

        // A wipe can end just before the success is noted, so the next wallet can still find it.
        connectionRecovery.withIdentityChange {}
        assertFalse(sut.isToldPaid("hash"))
        assertNull(sut.settledSendEvent("hash"))
    }

    @Test
    fun `a spark send whose caller was cancelled inside the send call ends at its invoice's expiry`() = test {
        whenever(sparkService.isSupported).thenReturn(true)
        whenever(sparkService.isConnected).thenReturn(true)
        whenever(sparkService.getInfo()).thenReturn(info(10_000uL).copy(lastSyncedAt = now.epochSeconds.toULong()))
        val prepared = unexpiredPrepared()
        whenever(sparkService.prepareSend(any(), anyOrNull(), anyOrNull())).thenReturn(prepared)
        whenever(sparkService.send(any(), anyOrNull())).doSuspendableAnswer { awaitCancellation() }
        val store = CacheStore(InMemoryDataStore(AppCacheData()), clock)
        val sut = createSut(store)
        sut.start(0).getOrThrow()
        val send = launch { sut.payInvoice("lnbc1", 100uL) }
        runCurrent()
        send.cancel()
        advanceUntilIdle()
        assertEquals(EarlierSend.Pending("hash"), sut.earlierLightningSend("lnbc1", "hash"))

        // Spark never lists the send, and syncs after its invoice expired.
        now += 2.hours
        whenever(sparkService.getInfo()).thenReturn(info(10_000uL).copy(lastSyncedAt = now.epochSeconds.toULong()))
        sparkEvents.emit(SdkEvent.Synced)
        advanceUntilIdle()

        assertFalse("hash" in store.data.first().sparkUncertainSends, "a cancelled send stayed held past expiry")
        assertNull(sut.earlierLightningSend("lnbc1", "hash"))
    }

    @Test
    fun `an older failure event leaves the row of a later failed attempt`() = test {
        whenever(sparkService.isSupported).thenReturn(true)
        whenever(sparkService.isConnected).thenReturn(true)
        val later = sentPayment(fees = 0).copy(id = "later", status = PaymentStatus.FAILED, timestamp = 20uL)
        val older = sentPayment(fees = 7).copy(id = "older", status = PaymentStatus.FAILED, timestamp = 1uL)
        whenever(sparkService.listPayments()).thenReturn(listOf(later, older))
        val sut = createSut()
        sut.start(0).getOrThrow()
        advanceUntilIdle()
        clearInvocations(activityRepo)

        sparkEvents.emit(SdkEvent.PaymentFailed(older))
        advanceUntilIdle()

        verify(activityRepo, never()).upsertActivity(argThat { this is Activity.Lightning && v1.fee == 7uL })
    }

    @Test
    fun `a spark send refused as expired stays in flight until its hold is cleared`() = test {
        whenever(sparkService.isSupported).thenReturn(true)
        whenever(sparkService.isConnected).thenReturn(true)
        whenever(sparkService.getInfo()).thenReturn(info(10_000uL).copy(lastSyncedAt = now.epochSeconds.toULong()))
        val prepared = unexpiredPrepared()
        whenever(sparkService.prepareSend(any(), anyOrNull(), anyOrNull())).thenReturn(prepared)
        whenever(sparkService.send(any(), anyOrNull())).thenAnswer {
            throw SdkException.InvalidInput("invoice has expired")
        }
        val backing = InMemoryDataStore(AppCacheData())
        lateinit var sut: SparkRepo
        val inFlightAtClear = mutableListOf<Boolean>()
        // A sync's sweep skips a send in flight, so the saved hold must be cleared before the send leaves it.
        val store = CacheStore(
            object : DataStore<AppCacheData> {
                override val data = backing.data

                override suspend fun updateData(transform: suspend (t: AppCacheData) -> AppCacheData): AppCacheData {
                    val wasHeld = "hash" in backing.data.first().sparkUncertainSends
                    val updated = backing.updateData(transform)
                    if (wasHeld && "hash" !in updated.sparkUncertainSends) {
                        inFlightAtClear += sut.isSendInFlight("hash")
                    }
                    return updated
                }
            },
            clock,
        )
        sut = createSut(store)
        sut.start(0).getOrThrow()

        assertIs<SparkError.InvoiceExpired>(sut.payInvoice("lnbc1", 100uL).exceptionOrNull())

        assertTrue(inFlightAtClear.isNotEmpty() && inFlightAtClear.all { it }, "a sync could take back the hold")
        assertFalse(sut.isSendInFlight("hash"))
        assertNull(sut.earlierLightningSend("lnbc1", "hash"))
    }

    @Test
    fun `a sync while the poll settles a spark send in doubt reports its failure once`() = test {
        whenever(sparkService.isSupported).thenReturn(true)
        whenever(sparkService.isConnected).thenReturn(true)
        whenever(sparkService.getInfo()).thenReturn(info(10_000uL).copy(lastSyncedAt = now.epochSeconds.toULong()))
        val prepared = unexpiredPrepared()
        whenever(sparkService.prepareSend(any(), anyOrNull(), anyOrNull())).thenReturn(prepared)
        val own = sentPayment(fees = 0).copy(
            id = "own",
            status = PaymentStatus.FAILED,
            timestamp = now.epochSeconds.toULong(),
        )
        // Spark lists the send's own failure once the send went out.
        var listed = emptyList<Payment>()
        whenever(sparkService.listPayments()).thenAnswer { listed }
        whenever(sparkService.send(any(), anyOrNull())).thenAnswer {
            listed = listOf(own.copy(id = it.getArgument(1)))
            throw SdkException.Generic("timeout")
        }
        val backing = InMemoryDataStore(AppCacheData())
        var isArmed = false
        // Spark syncs while the poll clears the saved hold.
        val store = CacheStore(
            object : DataStore<AppCacheData> {
                override val data = backing.data

                override suspend fun updateData(transform: suspend (t: AppCacheData) -> AppCacheData): AppCacheData {
                    val isClearing = "hash" in backing.data.first().sparkUncertainSends &&
                        "hash" !in transform(backing.data.first()).sparkUncertainSends
                    if (isArmed && isClearing) {
                        isArmed = false
                        sparkEvents.emit(SdkEvent.Synced)
                        delay(1.seconds)
                    }
                    return backing.updateData(transform)
                }
            },
            clock,
        )
        val sut = createSut(store)
        sut.start(0).getOrThrow()
        val events = mutableListOf<Event>()
        backgroundScope.launch { sut.nodeEvents.collect { events += it } }
        isArmed = true

        assertIs<PaymentPendingException>(sut.payInvoice("lnbc1", 100uL).exceptionOrNull())
        advanceUntilIdle()

        assertEquals(1, events.count { it is Event.PaymentFailed }, "the failure was reported twice")
    }

    @Test
    fun `a spark send's own failure the poll settled first is reported once`() = test {
        whenever(sparkService.isSupported).thenReturn(true)
        whenever(sparkService.isConnected).thenReturn(true)
        whenever(sparkService.getInfo()).thenReturn(info(10_000uL).copy(lastSyncedAt = now.epochSeconds.toULong()))
        val prepared = unexpiredPrepared()
        whenever(sparkService.prepareSend(any(), anyOrNull(), anyOrNull())).thenReturn(prepared)
        var own: Payment? = null
        whenever(sparkService.send(any(), anyOrNull())).thenAnswer {
            own = sentPayment(fees = 0).copy(
                id = it.getArgument(1),
                status = PaymentStatus.FAILED,
                timestamp = now.epochSeconds.toULong(),
            )
            throw SdkException.Generic("timeout")
        }
        whenever(sparkService.listPayments()).thenAnswer { listOfNotNull(own) }
        val sut = createSut()
        sut.start(0).getOrThrow()
        val events = mutableListOf<Event>()
        backgroundScope.launch { sut.nodeEvents.collect { events += it } }
        assertIs<PaymentPendingException>(sut.payInvoice("lnbc1", 100uL).exceptionOrNull())
        advanceUntilIdle()

        // Spark's callback for the same payment arrives after the poll settled it.
        sparkEvents.emit(SdkEvent.PaymentFailed(requireNotNull(own)))
        advanceUntilIdle()

        assertEquals(1, events.count { it is Event.PaymentFailed }, "the failure was reported twice")
    }

    @Test
    fun `a spark retry spark never lists reports its failure at expiry past a reported earlier failure`() = test {
        whenever(sparkService.isSupported).thenReturn(true)
        whenever(sparkService.isConnected).thenReturn(true)
        whenever(sparkService.getInfo()).thenReturn(info(10_000uL).copy(lastSyncedAt = now.epochSeconds.toULong()))
        val prepared = unexpiredPrepared()
        whenever(sparkService.prepareSend(any(), anyOrNull(), anyOrNull())).thenReturn(prepared)
        whenever(sparkService.send(any(), anyOrNull())).thenAnswer { throw SdkException.Generic("timeout") }
        val earlier = sentPayment(fees = 0).copy(id = "earlier", status = PaymentStatus.FAILED, timestamp = 1uL)
        whenever(sparkService.listPayments()).thenReturn(listOf(earlier))
        val sut = createSut()
        sut.start(0).getOrThrow()
        val events = mutableListOf<Event>()
        backgroundScope.launch { sut.nodeEvents.collect { events += it } }
        sparkEvents.emit(SdkEvent.PaymentFailed(earlier))
        advanceUntilIdle()
        assertIs<PaymentPendingException>(sut.payInvoice("lnbc1", 100uL).exceptionOrNull())
        advanceUntilIdle()

        now += 2.hours
        whenever(sparkService.getInfo()).thenReturn(info(10_000uL).copy(lastSyncedAt = now.epochSeconds.toULong()))
        sparkEvents.emit(SdkEvent.Synced)
        advanceUntilIdle()

        assertEquals(2, events.count { it is Event.PaymentFailed }, "the retry's failure was never reported")
    }

    @Test
    fun `a retry read as pending while the poll settles a send keeps its own success event`() = test {
        whenever(sparkService.isSupported).thenReturn(true)
        whenever(sparkService.isConnected).thenReturn(true)
        whenever(sparkService.getInfo()).thenReturn(info(10_000uL).copy(lastSyncedAt = now.epochSeconds.toULong()))
        val prepared = unexpiredPrepared()
        whenever(sparkService.prepareSend(any(), anyOrNull(), anyOrNull())).thenReturn(prepared)
        whenever(sparkService.send(any(), anyOrNull())).thenAnswer { throw SdkException.Generic("timeout") }
        val sut = createSut()
        sut.start(0).getOrThrow()
        val events = mutableListOf<Event>()
        backgroundScope.launch { sut.nodeEvents.collect { events += it } }
        assertIs<PaymentPendingException>(sut.payInvoice("lnbc1", 100uL).exceptionOrNull())
        val own = sentPayment(fees = 0).copy(
            id = sentKey(),
            status = PaymentStatus.FAILED,
            timestamp = now.epochSeconds.toULong(),
        )
        val retry = sentPayment(fees = 0).copy(
            id = "retry",
            status = PaymentStatus.PENDING,
            timestamp = now.epochSeconds.toULong() + 1uL,
        )
        // The poll reads the send's own failure, then a retry started meanwhile.
        val reads = ArrayDeque(listOf(listOf(own), listOf(own)))
        whenever(sparkService.listPayments()).thenAnswer { reads.removeFirstOrNull() ?: listOf(own, retry) }
        advanceUntilIdle()
        verify(cacheStore).removeSparkUncertainSend("hash")

        val paid = retry.copy(status = PaymentStatus.COMPLETED)
        whenever(sparkService.listPayments()).thenReturn(listOf(own, paid))
        sparkEvents.emit(SdkEvent.PaymentSucceeded(paid))
        advanceUntilIdle()

        assertTrue(events.any { it is Event.PaymentSuccessful }, "the retry's success was never reported")
    }

    @Test
    fun `a retry that enters spark's send call as the poll settles a send keeps its screen off the failure`() = test {
        whenever(sparkService.getInfo()).thenReturn(info(10_000uL))
        val events = settleWithRetryEntering(mutableListOf())

        assertTrue(events.none { it is Event.PaymentFailed }, "the earlier send's failure reached the retry's screen")
        verify(activityRepo, never()).upsertActivity(
            argThat { this is Activity.Lightning && v1.status == PaymentState.FAILED }
        )
    }

    @Test
    fun `a retry that enters spark's send call as the poll settles a send keeps its saved expiry`() = test {
        whenever(sparkService.getInfo()).thenReturn(info(10_000uL))
        val records = mutableListOf<String>()

        settleWithRetryEntering(records)

        assertEquals("add", records.last(), "the poll dropped the retry's saved send: $records")
    }

    @Test
    fun `a retry entering spark's send call during a failure event keeps its hold and its screen`() =
        test {
            whenever(sparkService.isSupported).thenReturn(true)
            whenever(sparkService.isConnected).thenReturn(true)
            whenever(sparkService.getInfo()).thenReturn(info(10_000uL).copy(lastSyncedAt = now.epochSeconds.toULong()))
            val prepared = unexpiredPrepared()
            whenever(sparkService.prepareSend(any(), anyOrNull(), anyOrNull())).thenReturn(prepared)
            val failed = sentPayment(fees = 0).copy(
                id = "failed",
                status = PaymentStatus.FAILED,
                timestamp = now.epochSeconds.toULong(),
            )
            val retrySending = CompletableDeferred<Payment>()
            var sends = 0
            whenever { sparkService.send(any(), anyOrNull()) }.doSuspendableAnswer {
                if (++sends == 1) failed else retrySending.await()
            }
            whenever(sparkService.listPayments()).thenReturn(listOf(failed))
            val records = mutableListOf<String>()
            whenever { cacheStore.addSparkSendHash(any(), anyOrNull()) }.doSuspendableAnswer { records += "add" }
            whenever { cacheStore.removeSparkSendHash(any()) }.doSuspendableAnswer { records += "remove" }
            whenever { cacheStore.addSparkUncertainSend(any(), any(), any()) }.doSuspendableAnswer { records += "hold" }
            whenever { cacheStore.removeSparkUncertainSend(any()) }.doSuspendableAnswer { records += "unhold" }
            val sut = createSut()
            sut.start(0).getOrThrow()
            sut.payInvoice("lnbc1", 100uL)
            advanceUntilIdle()
            var isArmed = true
            // The retry enters Spark's send call while the failure event writes its row.
            whenever { activityRepo.upsertActivity(any()) }.doSuspendableAnswer {
                if (isArmed) {
                    isArmed = false
                    backgroundScope.launch { sut.payInvoice("lnbc1", 100uL) }
                    var turns = 0
                    while (!sut.isSendInFlight("hash") && turns++ < RETRY_TURNS) yield()
                }
                Result.success(Unit)
            }
            records.clear()
            val events = mutableListOf<Event>()
            backgroundScope.launch { sut.nodeEvents.collect { events += it } }

            sparkEvents.emit(SdkEvent.PaymentFailed(failed))
            advanceUntilIdle()

            assertTrue(sut.isSendInFlight("hash"), "the retry never entered Spark's send call")
            assertEquals(listOf("add", "hold"), records, "the failure event dropped the retry's hold or saved send")
            assertTrue(events.none { it is Event.PaymentFailed }, "the earlier failure reached the retry's screen")
        }

    /** Settles a send in doubt on its own failure while a retry starts right after the poll takes the hold. */
    private suspend fun TestScope.settleWithRetryEntering(records: MutableList<String>): List<Event> {
        whenever(sparkService.isSupported).thenReturn(true)
        whenever(sparkService.isConnected).thenReturn(true)
        whenever(sparkService.getInfo()).thenReturn(info(10_000uL).copy(lastSyncedAt = now.epochSeconds.toULong()))
        val prepared = unexpiredPrepared()
        whenever(sparkService.prepareSend(any(), anyOrNull(), anyOrNull())).thenReturn(prepared)
        val retrySending = CompletableDeferred<Payment>()
        var sends = 0
        whenever { sparkService.send(any(), anyOrNull()) }.doSuspendableAnswer {
            if (++sends == 1) throw SdkException.Generic("timeout")
            retrySending.await()
        }
        whenever { cacheStore.addSparkSendHash(any(), anyOrNull()) }.doSuspendableAnswer { records += "add" }
        whenever { cacheStore.removeSparkSendHash(any()) }.doSuspendableAnswer { records += "remove" }
        val sut = createSut()
        sut.start(0).getOrThrow()
        val events = mutableListOf<Event>()
        backgroundScope.launch { sut.nodeEvents.collect { events += it } }
        var isArmed = false
        var isRetrying = false
        whenever { cacheStore.removeSparkUncertainSend(any()) }.doSuspendableAnswer {
            if (!isArmed) return@doSuspendableAnswer
            isArmed = false
            isRetrying = true
            backgroundScope.launch { sut.payInvoice("lnbc1", 100uL) }
        }
        assertIs<PaymentPendingException>(sut.payInvoice("lnbc1", 100uL).exceptionOrNull())
        val own = sentPayment(fees = 0).copy(
            id = sentKey(),
            status = PaymentStatus.FAILED,
            timestamp = now.epochSeconds.toULong(),
        )
        // Spark lists only the earlier send's failure while the retry runs, and the poll's read after the take gives
        // the retry the first chance to enter Spark's send call.
        whenever { sparkService.listPayments() }.doSuspendableAnswer {
            if (isRetrying) {
                isRetrying = false
                var turns = 0
                while (!sut.isSendInFlight("hash") && turns++ < RETRY_TURNS) yield()
            }
            listOf(own)
        }
        isArmed = true
        advanceUntilIdle()

        assertTrue(sut.isSendInFlight("hash"), "the retry never entered Spark's send call")
        return events
    }

    @Test
    fun `a spark send in doubt ends at once on its own failure`() = test {
        whenever(sparkService.isSupported).thenReturn(true)
        whenever(sparkService.isConnected).thenReturn(true)
        whenever(sparkService.getInfo()).thenReturn(info(10_000uL).copy(lastSyncedAt = now.epochSeconds.toULong()))
        val prepared = unexpiredPrepared()
        whenever(sparkService.prepareSend(any(), anyOrNull(), anyOrNull())).thenReturn(prepared)
        whenever(sparkService.send(any(), anyOrNull())).thenAnswer { throw SdkException.Generic("timeout") }
        val sut = createSut()
        sut.start(0).getOrThrow()
        val events = mutableListOf<Event>()
        backgroundScope.launch { sut.nodeEvents.collect { events += it } }
        val startedAt = now.epochSeconds.toULong()
        assertIs<PaymentPendingException>(sut.payInvoice("lnbc1", 100uL).exceptionOrNull())
        advanceUntilIdle()

        // Spark knows the send by the key it passed, and dates it by its own clock.
        val own = sentPayment(fees = 0).copy(id = sentKey(), status = PaymentStatus.FAILED, timestamp = startedAt - 5uL)
        whenever(sparkService.listPayments()).thenReturn(listOf(own))
        sparkEvents.emit(SdkEvent.PaymentFailed(own))
        advanceUntilIdle()

        assertEquals("hash", assertIs<Event.PaymentFailed>(events.single()).paymentHash)
        verify(activityRepo).upsertActivity(
            argThat { this is Activity.Lightning && v1.id == "hash" && v1.status == PaymentState.FAILED }
        )
        assertNull(sut.earlierLightningSend("lnbc1", "hash"))
        val sent = sentPayment(fees = 0)
        whenever(sparkService.send(any(), anyOrNull())).thenReturn(sent)
        sut.payInvoice("lnbc1", 100uL)
        verify(sparkService, times(2)).send(any(), anyOrNull())
    }

    @Test
    fun `a spark send in doubt fails its row once its invoice expires with only an earlier failure listed`() = test {
        whenever(sparkService.isSupported).thenReturn(true)
        whenever(sparkService.isConnected).thenReturn(true)
        whenever(sparkService.getInfo()).thenReturn(info(10_000uL).copy(lastSyncedAt = now.epochSeconds.toULong()))
        val prepared = unexpiredPrepared()
        whenever(sparkService.prepareSend(any(), anyOrNull(), anyOrNull())).thenReturn(prepared)
        whenever(sparkService.send(any(), anyOrNull())).thenAnswer { throw SdkException.Generic("timeout") }
        val sut = createSut()
        sut.start(0).getOrThrow()
        val events = mutableListOf<Event>()
        backgroundScope.launch { sut.nodeEvents.collect { events += it } }
        assertIs<PaymentPendingException>(sut.payInvoice("lnbc1", 100uL).exceptionOrNull())
        // Spark dates the failure before the send started, so it may be an earlier attempt's.
        val failed = sentPayment(fees = 0).copy(status = PaymentStatus.FAILED, timestamp = 1uL)
        whenever(sparkService.listPayments()).thenReturn(listOf(failed))
        advanceUntilIdle()

        now += 2.hours
        whenever(sparkService.getInfo()).thenReturn(info(10_000uL).copy(lastSyncedAt = now.epochSeconds.toULong()))
        sparkEvents.emit(SdkEvent.Synced)
        advanceUntilIdle()

        verify(activityRepo).upsertActivity(
            argThat { this is Activity.Lightning && v1.id == "hash" && v1.status == PaymentState.FAILED }
        )
        assertEquals("hash", assertIs<Event.PaymentFailed>(events.single()).paymentHash)
        assertNull(sut.earlierLightningSend("lnbc1", "hash"))
    }

    @Test
    fun `a spark retry started within the clock margin of an earlier failure stays held while only that is listed`() =
        test {
            whenever(sparkService.getInfo()).thenReturn(info(10_000uL))
            val (sut, events) = startRetryInMarginOfEarlierFailure()

            whenever(sparkService.getInfo()).thenReturn(
                info(10_000uL).copy(lastSyncedAt = now.epochSeconds.toULong() + 1uL)
            )
            sparkEvents.emit(SdkEvent.Synced)
            advanceUntilIdle()

            assertEquals(EarlierSend.Pending("hash"), sut.earlierLightningSend("lnbc1", "hash"))
            assertEquals(SparkLightningSend.Found(PaymentStatus.PENDING, null), sut.lightningSend("hash"))
            assertTrue(events.none { it is Event.PaymentFailed }, "An earlier attempt's failure ended the retry")
            verify(activityRepo, never()).upsertActivity(
                argThat { this is Activity.Lightning && v1.status != PaymentState.PENDING }
            )
        }

    @Test
    fun `a spark retry in the clock margin of an earlier failure fails its own row in place at expiry`() = test {
        whenever(sparkService.getInfo()).thenReturn(info(10_000uL))
        val (_, events, store) = startRetryInMarginOfEarlierFailure()
        val retryRow = storedSend(PaymentState.PENDING)
            .copy(value = 200uL, fee = 7uL, timestamp = now.epochSeconds.toULong())
        var row = retryRow
        whenever { activityRepo.getActivity(eq("hash"), any()) }.doSuspendableAnswer {
            Result.success(Activity.Lightning(row))
        }
        whenever { activityRepo.upsertActivity(any()) }.doSuspendableAnswer {
            row = (it.getArgument<Activity>(0) as Activity.Lightning).v1
            Result.success(Unit)
        }

        now += 2.hours
        whenever(sparkService.getInfo()).thenReturn(info(10_000uL).copy(lastSyncedAt = now.epochSeconds.toULong()))
        sparkEvents.emit(SdkEvent.Synced)
        advanceUntilIdle()

        assertEquals("hash", assertIs<Event.PaymentFailed>(events.single()).paymentHash)
        assertEquals(retryRow.copy(status = PaymentState.FAILED), row)

        // The next start's sync lists only the earlier attempt's failure.
        createSut(store).start(0).getOrThrow()

        assertEquals(retryRow.copy(status = PaymentState.FAILED), row, "A sync copied the earlier attempt's details")
    }

    /**
     * Attempt A fails, as Spark reports at once, and retry B starts 5 s later, within the clock margin of A's failure,
     * with an unknown outcome while Spark lists only A's failure.
     */
    private suspend fun TestScope.startRetryInMarginOfEarlierFailure(): Triple<SparkRepo, List<Event>, CacheStore> {
        val store = CacheStore(InMemoryDataStore(AppCacheData()), clock)
        whenever(sparkService.isSupported).thenReturn(true)
        whenever(sparkService.isConnected).thenReturn(true)
        whenever { sparkService.getInfo() }.thenReturn(info(10_000uL).copy(lastSyncedAt = now.epochSeconds.toULong()))
        val prepared = unexpiredPrepared()
        whenever { sparkService.prepareSend(any(), anyOrNull(), anyOrNull()) }.thenReturn(prepared)
        val earlier = sentPayment(fees = 0).copy(
            id = "earlier",
            status = PaymentStatus.FAILED,
            timestamp = now.epochSeconds.toULong(),
        )
        whenever { sparkService.send(any(), anyOrNull()) }.thenReturn(earlier)
        val sut = createSut(store)
        sut.start(0).getOrThrow()
        assertIs<SparkError.SendRefused>(sut.payInvoice("lnbc1", 100uL).exceptionOrNull())
        whenever { sparkService.listPayments() }.thenReturn(listOf(earlier))
        advanceUntilIdle()

        now += 5.seconds
        whenever { sparkService.send(any(), anyOrNull()) }.thenAnswer { throw SdkException.Generic("timeout") }
        val events = mutableListOf<Event>()
        backgroundScope.launch { sut.nodeEvents.collect { events += it } }
        assertIs<PaymentPendingException>(sut.payInvoice("lnbc1", 100uL).exceptionOrNull())
        advanceUntilIdle()
        clearInvocations(activityRepo)
        return Triple(sut, events, store)
    }

    @Test
    fun `a spark send held while a sync writes its list is not settled from that list`() = test {
        val store = CacheStore(InMemoryDataStore(AppCacheData()), clock)
        whenever(sparkService.isSupported).thenReturn(true)
        whenever(sparkService.isConnected).thenReturn(true)
        whenever(sparkService.getInfo()).thenAnswer { info(10_000uL).copy(lastSyncedAt = now.epochSeconds.toULong()) }
        val prepared = unexpiredPrepared()
        whenever(sparkService.prepareSend(any(), anyOrNull(), anyOrNull())).thenReturn(prepared)
        // The sync's list has no send of the invoice; Spark lists the send as pending once it went out.
        var listed = listOf(receivedPayment())
        whenever(sparkService.listPayments()).thenAnswer { listed }
        whenever(sparkService.send(any(), anyOrNull())).thenAnswer {
            listed = listed + sentPayment(fees = 0).copy(status = PaymentStatus.PENDING)
            throw SdkException.Generic("timeout")
        }
        val sut = createSut(store)
        val events = mutableListOf<Event>()
        backgroundScope.launch { sut.nodeEvents.collect { events += it } }
        var isArmed = true
        // The send starts while the sync writes its list, and its invoice expires before the sync settles holds.
        whenever { activityRepo.upsertActivity(any()) }.doSuspendableAnswer {
            if (isArmed) {
                isArmed = false
                assertIs<PaymentPendingException>(sut.payInvoice("lnbc1", 100uL).exceptionOrNull())
                now += 2.hours
            }
            Result.success(Unit)
        }

        sut.start(0).getOrThrow()
        advanceUntilIdle()

        assertFalse(isArmed)
        assertTrue(events.none { it is Event.PaymentFailed }, "A sync's older list failed a send Spark is paying")
    }

    @Test
    fun `a spark send that failed lets a retry of its invoice send again`() = test {
        whenever(sparkService.isSupported).thenReturn(true)
        whenever(sparkService.isConnected).thenReturn(true)
        whenever(sparkService.getInfo()).thenReturn(info(10_000uL).copy(lastSyncedAt = now.epochSeconds.toULong()))
        val prepared = unexpiredPrepared()
        whenever(sparkService.prepareSend(any(), anyOrNull(), anyOrNull())).thenReturn(prepared)
        val failed = sentPayment(fees = 0).copy(status = PaymentStatus.FAILED, timestamp = now.epochSeconds.toULong())
        whenever(sparkService.send(any(), anyOrNull())).thenReturn(failed)
        val sut = createSut()
        sut.start(0).getOrThrow()
        sut.payInvoice("lnbc1", 100uL)
        whenever(sparkService.listPayments()).thenReturn(listOf(failed))
        advanceUntilIdle()

        sut.payInvoice("lnbc1", 100uL)

        verify(sparkService, times(2)).send(any(), anyOrNull())
    }

    @Test
    fun `a spark retry's success decides its activity row over an earlier attempt's failure`() = test {
        whenever(sparkService.isConnected).thenReturn(true)
        val success = sentPayment(fees = 0).copy(id = "retry", timestamp = 5uL)
        val earlierFailure = sentPayment(fees = 0).copy(id = "earlier", status = PaymentStatus.FAILED, timestamp = 1uL)
        whenever { sparkService.listPayments() }.thenReturn(listOf(success, earlierFailure))
        val sut = createSut()

        sut.start(0).getOrThrow()

        verify(activityRepo).upsertActivity(
            argThat { this is Activity.Lightning && v1.id == "hash" && v1.status == PaymentState.SUCCEEDED }
        )
        verify(activityRepo, never()).upsertActivity(
            argThat { this is Activity.Lightning && v1.status == PaymentState.FAILED }
        )
    }

    @Test
    fun `an uncertain spark retry stays held after a restart while spark lists only its older failure`() = test {
        whenever(sparkService.getInfo()).thenReturn(info(10_000uL))
        assertUncertainRetryHeldAfterRestart(syncError = null)
    }

    @Test
    fun `an uncertain spark retry stays held after a restart whose first sync fails`() = test {
        whenever(sparkService.getInfo()).thenReturn(info(10_000uL))
        assertUncertainRetryHeldAfterRestart(syncError = SyncError.Network("operators unreachable"))
    }

    private suspend fun TestScope.assertUncertainRetryHeldAfterRestart(syncError: SyncError?) {
        val store = CacheStore(InMemoryDataStore(AppCacheData()), clock)
        whenever(sparkService.isConnected).thenReturn(true)
        val prepared = unexpiredPrepared()
        whenever { sparkService.prepareSend(any(), anyOrNull(), anyOrNull()) }.thenReturn(prepared)
        whenever { sparkService.send(any(), anyOrNull()) }.thenAnswer { throw SdkException.Generic("timeout") }
        // An earlier attempt of the invoice failed, and the retry's outcome is unknown when the app stops.
        whenever { sparkService.listPayments() }
            .thenReturn(listOf(sentPayment(fees = 0).copy(status = PaymentStatus.FAILED)))
        whenever { sparkService.getInfo() }.thenReturn(
            info(10_000uL).copy(lastSyncError = SyncError.Network("operators unreachable"))
        )
        val before = createSut(store)
        before.start(0).getOrThrow()
        assertIs<PaymentPendingException>(before.payInvoice("lnbc1", 100uL).exceptionOrNull())
        runCurrent()

        whenever { sparkService.getInfo() }.thenReturn(
            info(10_000uL).copy(lastSyncError = syncError, lastSyncedAt = now.epochSeconds.toULong() + 1uL)
        )
        clearInvocations(activityRepo)
        val after = createSut(store)
        after.start(0).getOrThrow()

        verify(activityRepo, never()).upsertActivity(
            argThat { this is Activity.Lightning && v1.status == PaymentState.FAILED }
        )
        assertTrue("hash" in store.data.first().sparkSendHashes, "A restart released a retry Spark may resume")
        assertEquals(SparkLightningSend.Found(PaymentStatus.PENDING, null), after.lightningSend("hash"))
        assertEquals(EarlierSend.Pending("hash"), after.earlierLightningSend("lnbc1", "hash"))
    }

    @Test
    fun `a held spark send whose own failure a restart's sync lists frees its invoice without another read`() = test {
        val store = CacheStore(InMemoryDataStore(AppCacheData()), clock)
        whenever(sparkService.isConnected).thenReturn(true)
        val prepared = unexpiredPrepared()
        whenever { sparkService.prepareSend(any(), anyOrNull(), anyOrNull()) }.thenReturn(prepared)
        whenever { sparkService.send(any(), anyOrNull()) }.thenAnswer { throw SdkException.Generic("timeout") }
        whenever { sparkService.listPayments() }.thenReturn(emptyList())
        whenever { sparkService.getInfo() }.thenReturn(
            info(10_000uL).copy(lastSyncError = SyncError.Network("operators unreachable"))
        )
        val before = createSut(store)
        before.start(0).getOrThrow()
        assertIs<PaymentPendingException>(before.payInvoice("lnbc1", 100uL).exceptionOrNull())
        runCurrent()
        assertTrue("hash" in store.data.first().sparkUncertainSends)

        whenever { sparkService.getInfo() }.thenReturn(
            info(10_000uL).copy(lastSyncedAt = now.epochSeconds.toULong() + 1uL)
        )
        // Spark lists the send's own failure to the restart's sync, and every read after it fails.
        val failed = sentPayment(fees = 0).copy(
            id = sentKey(),
            status = PaymentStatus.FAILED,
            timestamp = now.epochSeconds.toULong(),
        )
        var isListed = true
        whenever { sparkService.listPayments() }.doSuspendableAnswer {
            if (isListed) listOf(failed) else throw SdkException.Generic("offline")
        }
        whenever { activityRepo.upsertActivity(any()) }.doSuspendableAnswer {
            isListed = false
            Result.success(Unit)
        }
        val after = createSut(store)
        after.start(0).getOrThrow()

        val cache = store.data.first()
        assertFalse("hash" in cache.sparkUncertainSends, "A restart kept the hold of a send Spark listed as failed")
        assertFalse("hash" in cache.sparkSendHashes, "A restart kept a failed send's invoice from the node")
    }

    @Test
    fun `a spark retry cut off by process death stays held after a restart while spark lists only its older failure`() =
        test {
            whenever(sparkService.getInfo()).thenReturn(info(10_000uL))
            val store = CacheStore(InMemoryDataStore(AppCacheData()), clock)
            whenever(sparkService.isConnected).thenReturn(true)
            val prepared = unexpiredPrepared()
            whenever { sparkService.prepareSend(any(), anyOrNull(), anyOrNull()) }.thenReturn(prepared)
            // The process dies inside Spark's send call, so the call never returns.
            whenever { sparkService.send(any(), anyOrNull()) }.doSuspendableAnswer { awaitCancellation() }
            whenever { sparkService.listPayments() }
                .thenReturn(listOf(sentPayment(fees = 0).copy(status = PaymentStatus.FAILED)))
            val before = createSut(store)
            before.start(0).getOrThrow()
            backgroundScope.launch { before.payInvoice("lnbc1", 100uL) }
            runCurrent()

            whenever { sparkService.getInfo() }.thenReturn(
                info(10_000uL).copy(lastSyncedAt = now.epochSeconds.toULong() + 1uL)
            )
            val after = createSut(store)
            after.start(0).getOrThrow()

            assertEquals(
                EarlierSend.Pending("hash"),
                after.earlierLightningSend("lnbc1", "hash"),
                "A restart released a retry Spark may resume to the node",
            )
            assertEquals(SparkLightningSend.Found(PaymentStatus.PENDING, null), after.lightningSend("hash"))
        }

    @Test
    fun `a cancelled spark retry stays held while spark lists only its older failure`() = test {
        whenever(sparkService.getInfo()).thenReturn(info(10_000uL))
        val store = CacheStore(InMemoryDataStore(AppCacheData()), clock)
        whenever(sparkService.isConnected).thenReturn(true)
        val prepared = unexpiredPrepared()
        whenever { sparkService.prepareSend(any(), anyOrNull(), anyOrNull()) }.thenReturn(prepared)
        whenever { sparkService.send(any(), anyOrNull()) }.doSuspendableAnswer { awaitCancellation() }
        whenever { sparkService.listPayments() }
            .thenReturn(listOf(sentPayment(fees = 0).copy(status = PaymentStatus.FAILED)))
        val sut = createSut(store)
        sut.start(0).getOrThrow()
        val events = mutableListOf<Event>()
        backgroundScope.launch { sut.nodeEvents.collect { events += it } }
        val sending = launch { sut.payInvoice("lnbc1", 100uL) }
        runCurrent()

        sending.cancel()
        runCurrent()

        assertTrue(sut.holdsSend("hash"), "An earlier attempt's late failure could end the cancelled send")
        sparkEvents.emit(SdkEvent.PaymentFailed(sentPayment(fees = 0).copy(status = PaymentStatus.FAILED)))
        runCurrent()
        assertTrue(sut.holdsSend("hash"))
        assertTrue(events.none { it is Event.PaymentFailed })
        assertEquals(
            EarlierSend.Pending("hash"),
            sut.earlierLightningSend("lnbc1", "hash"),
            "A cancelled send released a retry Spark may resume to the node",
        )
        assertEquals(SparkLightningSend.Found(PaymentStatus.PENDING, null), sut.lightningSend("hash"))
    }

    @Test
    fun `a cancelled spark send ends with its own failure`() = test {
        val store = CacheStore(InMemoryDataStore(AppCacheData()), clock)
        whenever(sparkService.isSupported).thenReturn(true)
        whenever(sparkService.isConnected).thenReturn(true)
        whenever(sparkService.getInfo()).thenAnswer { info(10_000uL).copy(lastSyncedAt = now.epochSeconds.toULong()) }
        whenever(sparkService.listPayments()).thenReturn(emptyList())
        val prepared = unexpiredPrepared()
        whenever { sparkService.prepareSend(any(), anyOrNull(), anyOrNull()) }.thenReturn(prepared)
        whenever { sparkService.send(any(), anyOrNull()) }.doSuspendableAnswer { awaitCancellation() }
        val sut = createSut(store)
        sut.start(0).getOrThrow()
        val events = mutableListOf<Event>()
        backgroundScope.launch { sut.nodeEvents.collect { events += it } }
        val sending = launch { sut.payInvoice("lnbc1", 100uL) }
        runCurrent()
        sending.cancel()
        runCurrent()
        assertTrue(sut.holdsSend("hash"))

        val failed = sentPayment(fees = 0).copy(id = "hash-0", status = PaymentStatus.FAILED)
        whenever(sparkService.listPayments()).thenReturn(listOf(failed))
        sparkEvents.emit(SdkEvent.PaymentFailed(failed))
        runCurrent()

        assertFalse(sut.holdsSend("hash"), "The send's own failure left it held")
        assertEquals("hash", assertIs<Event.PaymentFailed>(events.single()).paymentHash)
    }

    @Test
    fun `an uncertain spark retry past an older failure reads as pending to paykit and quickpay`() = test {
        val store = CacheStore(InMemoryDataStore(AppCacheData()), clock)
        store.addSparkSendHash("hash", expiresAt = now.epochSeconds + 3_600)
        store.addSparkUncertainSend("hash", now.epochSeconds, "older-build")
        whenever(sparkService.isConnected).thenReturn(true)
        whenever { sparkService.listPayments() }
            .thenReturn(listOf(sentPayment(fees = 0).copy(status = PaymentStatus.FAILED)))
        val sut = createSut(store)
        sut.start(0).getOrThrow()

        assertEquals(SparkLightningSend.Found(PaymentStatus.PENDING, null), sut.lightningSend("hash"))
        assertEquals(
            SparkSendStatus(PaymentStatus.PENDING),
            sut.lightningSendStatuses()?.get("hash"),
            "QuickPay reads an uncertain retry as failed",
        )
        assertTrue(
            "hash" in sut.attemptedLightningPaymentHashes().orEmpty(),
            "Paykit reads an uncertain retry as never attempted",
        )
    }

    private fun stubListEndingHoldWithSuccess(completed: Payment, earlier: Payment) {
        var isEnded = false
        whenever { sparkService.listPayments() }.doSuspendableAnswer {
            if (!isEnded) {
                isEnded = true
                sparkEvents.emit(SdkEvent.PaymentSucceeded(completed))
                delay(1.milliseconds)
            }
            listOf(earlier)
        }
    }

    private fun unexpiredPrepared(): PrepareSendPaymentResponse {
        val details = mock<Bolt11InvoiceDetails> {
            on { paymentHash } doReturn "hash"
            on { timestamp }.thenAnswer { now.epochSeconds }
            on { expiry }.thenAnswer { 3_600L }
        }
        return prepared(feeSats = 0uL).copy(paymentMethod = SendPaymentMethod.Bolt11Invoice(details, null, 0uL))
    }

    @Test
    fun `an uncertain spark send is settled when spark syncs after its polling stopped`() = test {
        whenever(sparkService.isConnected).thenReturn(true)
        val prepared = prepared(feeSats = 0uL)
        whenever { sparkService.prepareSend(any(), anyOrNull(), anyOrNull()) }.thenReturn(prepared)
        whenever { sparkService.send(any(), anyOrNull()) }.thenAnswer { throw SdkException.Generic("timeout") }
        whenever { sparkService.getInfo() }.thenReturn(
            info(10_000uL).copy(lastSyncError = SyncError.Network("operators unreachable"))
        )
        val sut = createSut()
        sut.start(0).getOrThrow()
        val events = mutableListOf<Event>()
        backgroundScope.launch { sut.nodeEvents.collect { events += it } }
        runCurrent()
        assertIs<PaymentPendingException>(sut.payInvoice("lnbc1", 100uL).exceptionOrNull())
        advanceUntilIdle()

        // Back online after every poll gave up, Spark syncs and holds no such send.
        whenever { sparkService.getInfo() }.thenReturn(
            info(10_000uL).copy(lastSyncedAt = now.epochSeconds.toULong() + 1uL)
        )
        sparkEvents.emit(SdkEvent.Synced)
        advanceUntilIdle()

        assertEquals("hash", assertIs<Event.PaymentFailed>(events.single()).paymentHash)
    }

    @Test
    fun `a spark send that fails after its polling stopped no longer holds the node off`() = test {
        whenever(sparkService.isSupported).thenReturn(true)
        whenever(sparkService.isConnected).thenReturn(true)
        val prepared = unexpiredPrepared()
        whenever { sparkService.prepareSend(any(), anyOrNull(), anyOrNull()) }.thenReturn(prepared)
        whenever { sparkService.send(any(), anyOrNull()) }.thenAnswer { throw SdkException.Generic("timeout") }
        val sut = createSut()
        sut.start(0).getOrThrow()
        whenever { sparkService.getInfo() }.thenReturn(
            info(10_000uL).copy(lastSyncError = SyncError.Network("operators unreachable"))
        )
        assertIs<PaymentPendingException>(sut.payInvoice("lnbc1", 100uL).exceptionOrNull())
        advanceUntilIdle()

        // Spark resumes the send later and it fails.
        val failed = sentPayment(fees = 0).copy(
            id = sentKey(),
            status = PaymentStatus.FAILED,
            timestamp = now.epochSeconds.toULong(),
        )
        whenever { sparkService.listPayments() }.thenReturn(listOf(failed))
        sparkEvents.emit(SdkEvent.PaymentFailed(failed))
        advanceUntilIdle()

        assertNull(sut.earlierLightningSend("lnbc1", "hash"), "a failed send still held the node's retry")
    }

    @Test
    fun `a spark send missing after a sync that reached spark stays pending until its invoice expires`() = test {
        whenever(sparkService.isSupported).thenReturn(true)
        whenever(sparkService.isConnected).thenReturn(true)
        val details = mock<Bolt11InvoiceDetails> {
            on { paymentHash } doReturn "hash"
            on { timestamp }.thenAnswer { now.epochSeconds }
            on { expiry }.thenAnswer { 3_600L }
        }
        val unexpired = prepared(feeSats = 0uL)
            .copy(paymentMethod = SendPaymentMethod.Bolt11Invoice(details, null, 0uL))
        whenever { sparkService.prepareSend(any(), anyOrNull(), anyOrNull()) }.thenReturn(unexpired)
        whenever { sparkService.send(any(), anyOrNull()) }.thenAnswer { throw SdkException.Generic("timeout") }
        val sut = createSut()
        sut.start(0).getOrThrow()
        val events = mutableListOf<Event>()
        backgroundScope.launch { sut.nodeEvents.collect { events += it } }
        runCurrent()
        // Every sync after the failure reaches Spark, yet Spark lists no such send: resuming it may have failed.
        whenever { sparkService.getInfo() }.thenReturn(
            info(10_000uL).copy(lastSyncedAt = now.epochSeconds.toULong() + 1uL)
        )

        assertIs<PaymentPendingException>(sut.payInvoice("lnbc1", 100uL).exceptionOrNull())
        advanceUntilIdle()
        sparkEvents.emit(SdkEvent.Synced)
        advanceUntilIdle()

        assertTrue(events.none { it is Event.PaymentFailed }, "a send Spark may still finish was reported failed")
        assertEquals(EarlierSend.Pending("hash"), sut.earlierLightningSend("lnbc1", "hash"))
    }

    @Test
    fun `an unlisted spark send ends only once spark synced after its invoice expired`() = test {
        whenever(sparkService.getInfo()).thenReturn(info(10_000uL))
        val (sut, events) = startUncertainSend()

        // Spark also reports Synced for a partial or skipped sync, which leaves the time of its last one.
        now += 2.hours
        sparkEvents.emit(SdkEvent.Synced)
        advanceUntilIdle()
        assertTrue(events.isEmpty(), "a list from before the expiry ended the send")
        assertEquals(SparkLightningSend.Found(PaymentStatus.PENDING, null), sut.lightningSend("hash"))

        stubSyncedAt(now)
        sparkEvents.emit(SdkEvent.Synced)
        advanceUntilIdle()
        assertEquals("hash", assertIs<Event.PaymentFailed>(events.single()).paymentHash)
        assertEquals(SparkLightningSend.NotFound, sut.lightningSend("hash"))
    }

    @Test
    fun `an earlier try's failure never ends an expired spark send before spark synced again`() = test {
        whenever(sparkService.getInfo()).thenReturn(info(10_000uL))
        val (sut, events) = startUncertainSend()
        val earlier = sentPayment(fees = 0).copy(id = "earlier", status = PaymentStatus.FAILED)
        for (listed in listOf(listOf(earlier), emptyList())) {
            whenever { sparkService.listPayments() }.thenReturn(listed)

            now += 2.hours
            sparkEvents.emit(SdkEvent.PaymentFailed(earlier))
            advanceUntilIdle()

            assertTrue(events.isEmpty(), "an earlier try's failure ended the send")
            assertEquals(SparkLightningSend.Found(PaymentStatus.PENDING, null), sut.lightningSend("hash"))
        }
    }

    @Test
    fun `a list read before spark's sync after the expiry ends no spark send`() = test {
        val sentAt = now
        now += 2.hours
        for (staleReads in 1..4) {
            stubSyncedAt(sentAt + 1.seconds)
            var reads = 0
            whenever { sparkService.listPayments() }.doSuspendableAnswer {
                reads++
                // Spark finishes the send in a sync that ends right after its list was read.
                if (reads == staleReads) stubSyncedAt(now)
                if (reads > staleReads) listOf(sentPayment(fees = 0).copy(id = "attempt")) else emptyList()
            }
            whenever(sparkService.isSupported).thenReturn(true)
            whenever(sparkService.isConnected).thenReturn(true)
            val held = AppCacheData(
                sparkSendHashes = listOf("hash"),
                sparkSendExpiries = mapOf("hash" to sentAt.epochSeconds + 3_600),
                sparkUncertainSends = mapOf("hash" to sentAt.epochSeconds),
                sparkSendAttemptIds = mapOf("hash" to "attempt"),
            )
            val sut = createSut(CacheStore(InMemoryDataStore(held), clock))
            val events = mutableListOf<Event>()
            backgroundScope.launch { sut.nodeEvents.collect { events += it } }

            sut.start(0).getOrThrow()
            sparkEvents.emit(SdkEvent.Synced)
            advanceUntilIdle()

            assertTrue(events.none { it is Event.PaymentFailed }, "read $staleReads failed a send Spark finished")
        }
    }

    @Test
    fun `an expired spark send the activity list has as paid stays pending until spark tells it`() = test {
        whenever(sparkService.getInfo()).thenReturn(info(10_000uL))
        val pending = SparkLightningSend.Found(PaymentStatus.PENDING, null)
        val earlier = sentPayment(fees = 0).copy(id = "earlier", status = PaymentStatus.FAILED)
        for (listed in listOf(emptyList(), listOf(earlier))) {
            val (sut, events) = startUncertainSend()
            whenever { activityRepo.getActivity(eq("hash"), any()) }
                .thenReturn(Result.success(Activity.Lightning(storedSend(PaymentState.SUCCEEDED))))
            whenever { sparkService.listPayments() }.thenReturn(listed)
            now += 2.hours
            stubSyncedAt(now)

            // Its success is saved, but the app stopped before its hold ended.
            sparkEvents.emit(SdkEvent.Synced)
            advanceUntilIdle()
            assertTrue(events.isEmpty(), "a paid send was reported failed")
            assertEquals(pending, sut.lightningSend("hash", checksActivity = true))

            // Spark's event ends the hold before its list shows the payment.
            val paid = sentPayment(fees = 0).copy(id = sentKey())
            sparkEvents.emit(SdkEvent.PaymentSucceeded(paid))
            advanceUntilIdle()
            assertIs<Event.PaymentSuccessful>(events.single())
            for (list in listOf(listed, listed + paid)) {
                whenever { sparkService.listPayments() }.thenReturn(list)
                val settled = assertIs<SparkLightningSend.Found>(sut.lightningSend("hash", checksActivity = true))
                assertEquals(PaymentStatus.COMPLETED, settled.status)
            }
        }
    }

    @Test
    fun `a send spark told as paid never reads as failed, also when its row can't be saved`() = test {
        whenever(sparkService.getInfo()).thenReturn(info(10_000uL))
        val paid = SparkLightningSend.Found(PaymentStatus.COMPLETED, "preimage", 1uL)
        val earlier = sentPayment(fees = 0).copy(id = "earlier", status = PaymentStatus.FAILED)
        val (sut, events) = startUncertainSend()
        whenever { activityRepo.getActivity(eq("hash"), any()) }
            .thenReturn(Result.success(Activity.Lightning(storedSend(PaymentState.FAILED))))
        whenever { activityRepo.upsertActivity(any()) }.thenReturn(Result.failure(AppError("disk full")))
        whenever { sparkService.listPayments() }.thenReturn(listOf(earlier))

        sparkEvents.emit(SdkEvent.PaymentSucceeded(sentPayment(fees = 0).copy(id = sentKey())))
        advanceUntilIdle()

        assertIs<Event.PaymentSuccessful>(events.single())
        assertEquals(paid, sut.lightningSend("hash", checksActivity = true))
    }

    @Test
    fun `a send spark answered as paid never reads as failed while only an earlier try is listed`() = test {
        val paid = SparkLightningSend.Found(PaymentStatus.COMPLETED, "preimage", 1uL)
        val earlier = sentPayment(fees = 0).copy(id = "earlier", status = PaymentStatus.FAILED)
        whenever(sparkService.isConnected).thenReturn(true)
        val prepared = unexpiredPrepared()
        whenever { sparkService.prepareSend(any(), anyOrNull(), anyOrNull()) }.thenReturn(prepared)
        whenever { sparkService.send(any(), anyOrNull()) }.thenReturn(sentPayment(fees = 0))
        whenever { sparkService.listPayments() }.thenReturn(listOf(earlier))
        val sut = createSut(CacheStore(InMemoryDataStore(AppCacheData()), clock))
        sut.start(0).getOrThrow()
        stubSyncedAt(now + 1.seconds)

        sut.payInvoice("lnbc1", 100uL).getOrThrow()

        // No event of it was told yet.
        assertEquals(paid, sut.lightningSend("hash", checksActivity = true))
    }

    /** Sends an invoice that expires in an hour, of which Spark never tells the outcome, though it synced since. */
    private suspend fun TestScope.startUncertainSend(): Pair<SparkRepo, List<Event>> {
        whenever(sparkService.isSupported).thenReturn(true)
        whenever(sparkService.isConnected).thenReturn(true)
        val prepared = unexpiredPrepared()
        whenever { sparkService.prepareSend(any(), anyOrNull(), anyOrNull()) }.thenReturn(prepared)
        whenever { sparkService.send(any(), anyOrNull()) }.thenAnswer { throw SdkException.Generic("timeout") }
        whenever { sparkService.listPayments() }.thenReturn(emptyList())
        whenever { activityRepo.getActivity(any(), any()) }.thenReturn(Result.success(null))
        val sut = createSut(CacheStore(InMemoryDataStore(AppCacheData()), clock))
        sut.start(0).getOrThrow()
        val events = mutableListOf<Event>()
        backgroundScope.launch { sut.nodeEvents.collect { events += it } }
        stubSyncedAt(now + 1.seconds)
        assertIs<PaymentPendingException>(sut.payInvoice("lnbc1", 100uL).exceptionOrNull())
        advanceUntilIdle()
        return sut to events
    }

    private suspend fun stubSyncedAt(time: Instant) {
        whenever(sparkService.getInfo()).thenReturn(info(10_000uL).copy(lastSyncedAt = time.epochSeconds.toULong()))
    }

    private fun info(balanceSats: ULong) = GetInfoResponse(
        identityPubkey = "pubkey",
        balanceSats = balanceSats,
        tokenBalances = emptyMap(),
        recoverableFundsSats = 0uL,
        lastSyncError = null,
        lastSyncedAt = 1uL,
    )

    private fun prepared(
        feeSats: ULong,
        createdAt: ULong = 0uL,
        expirySecs: ULong = 0uL,
    ): PrepareSendPaymentResponse {
        val details = mock<Bolt11InvoiceDetails> {
            on { paymentHash } doReturn "hash"
            on { timestamp } doReturn createdAt
            on { expiry } doReturn expirySecs
        }
        return PrepareSendPaymentResponse(
            paymentMethod = SendPaymentMethod.Bolt11Invoice(details, null, feeSats),
            amount = BigInteger.valueOf(100),
            tokenIdentifier = null,
            conversionEstimate = null,
            feePolicy = FeePolicy.FEES_EXCLUDED,
        )
    }

    private fun withdrawal(expiresAt: ULong, amountSats: Long = 10_000): PrepareSendPaymentResponse {
        val speed = SendOnchainSpeedFeeQuote(userFeeSat = 300uL, l1BroadcastFeeSat = 200uL)
        val quote = SendOnchainFeeQuote("quote", expiresAt, speed, speed, speed, isEstimate = false)
        return PrepareSendPaymentResponse(
            paymentMethod = SendPaymentMethod.BitcoinAddress(mock<BitcoinAddressDetails>(), quote),
            amount = BigInteger.valueOf(amountSats),
            tokenIdentifier = null,
            conversionEstimate = null,
            feePolicy = FeePolicy.FEES_INCLUDED,
        )
    }

    private fun receivedPayment() = sentPayment(fees = 0).copy(id = "receive", paymentType = PaymentType.RECEIVE)

    /** Emits [event] as the service does once Spark told the current wallet of it. */
    private suspend fun MutableSharedFlow<SparkEvent>.emit(event: SdkEvent) =
        emit(SparkEvent(event, connectionRecovery.currentGeneration()))

    private val waitingDeposit = DepositInfo("txid", 0u, 50_000uL, false, null, null, null, null, null, null)

    private fun listDeposit() {
        whenever { sparkService.listUnclaimedDeposits() }.thenReturn(listOf(waitingDeposit))
    }

    private fun quote(earlyFee: ULong?) = FetchClaimDepositQuoteResponse(
        amountSats = 50_000uL,
        confirmations = 0u,
        instant = earlyFee?.let { ClaimDepositQuote(0u, 50_000uL - it, it, 200uL, false) },
        mature = ClaimDepositQuote(3u, 49_802uL, 198uL, null, true),
    )

    private fun depositPayment() = sentPayment(fees = 300).copy(
        id = "deposit",
        paymentType = PaymentType.RECEIVE,
        method = PaymentMethod.DEPOSIT,
        details = PaymentDetails.Deposit(txId = "txid", vout = 0u),
    )

    private fun Payment.withHash(
        hash: String,
        invoice: String = (details as PaymentDetails.Lightning).invoice,
    ): Payment {
        val lightning = details as PaymentDetails.Lightning
        val htlcDetails = lightning.htlcDetails.copy(paymentHash = hash)
        return copy(details = lightning.copy(invoice = invoice, htlcDetails = htlcDetails))
    }

    @Test
    fun `a spark send's own failure ends its hold while the phone clock runs ahead of spark's`() = test {
        val store = CacheStore(InMemoryDataStore(AppCacheData()), clock)
        whenever(sparkService.isConnected).thenReturn(true)
        whenever(sparkService.getInfo()).thenReturn(info(10_000uL).copy(lastSyncedAt = now.epochSeconds.toULong()))
        val prepared = unexpiredPrepared()
        whenever(sparkService.prepareSend(any(), anyOrNull(), anyOrNull())).thenReturn(prepared)
        // The phone clock runs 30 s ahead of Spark's, which dates the send.
        val pending = sentPayment(fees = 0).copy(
            status = PaymentStatus.PENDING,
            timestamp = now.epochSeconds.toULong() - 30uL,
        )
        whenever(sparkService.send(any(), anyOrNull())).thenAnswer { pending.copy(id = it.getArgument(1)) }
        val sut = createSut(store)
        sut.start(0).getOrThrow()
        val events = mutableListOf<Event>()
        backgroundScope.launch { sut.nodeEvents.collect { events += it } }
        assertEquals("hash", sut.payInvoice("lnbc1", 100uL).getOrThrow())
        runCurrent()

        val failed = pending.copy(id = sentKey(), status = PaymentStatus.FAILED)
        whenever(sparkService.listPayments()).thenReturn(listOf(failed))
        sparkEvents.emit(SdkEvent.PaymentFailed(failed))
        advanceUntilIdle()

        assertTrue(events.any { it is Event.PaymentFailed }, "the send's own failure never reached the send screen")
        assertFalse("hash" in store.data.first().sparkUncertainSends, "the failed send kept its hold")
        assertNull(sut.earlierLightningSend("lnbc1", "hash"), "the failed send still refuses a retry")
    }

    @Test
    fun `a spark send settled before its poll starts forces no extra wallet sync`() = test {
        val store = CacheStore(InMemoryDataStore(AppCacheData()), clock)
        whenever(sparkService.isConnected).thenReturn(true)
        whenever(sparkService.getInfo()).thenReturn(info(10_000uL).copy(lastSyncedAt = now.epochSeconds.toULong()))
        val prepared = unexpiredPrepared()
        whenever(sparkService.prepareSend(any(), anyOrNull(), anyOrNull())).thenReturn(prepared)
        val pending = sentPayment(fees = 0).copy(status = PaymentStatus.PENDING, timestamp = now.epochSeconds.toULong())
        whenever(sparkService.send(any(), anyOrNull())).thenAnswer { pending.copy(id = it.getArgument(1)) }
        val sut = createSut(store)
        sut.start(0).getOrThrow()
        assertEquals("hash", sut.payInvoice("lnbc1", 100uL).getOrThrow())
        runCurrent()
        // Spark settles the send at once, before the poll's first pass.
        val completed = pending.copy(id = sentKey(), status = PaymentStatus.COMPLETED)
        whenever(sparkService.listPayments()).thenReturn(listOf(completed))
        sparkEvents.emit(SdkEvent.PaymentSucceeded(completed))
        runCurrent()
        assertFalse("hash" in store.data.first().sparkUncertainSends)
        clearInvocations(sparkService)

        advanceUntilIdle()

        verify(sparkService, never()).syncWallet()
    }

    @Test
    fun `a held spark send that failed while closed updates its row without reporting at launch`() = test {
        val sentAt = now.epochSeconds
        // Spark took the send, then the app closed; the send failed while it was closed.
        val store = CacheStore(
            InMemoryDataStore(
                AppCacheData(
                    sparkSendHashes = listOf("hash"),
                    sparkSendExpiries = mapOf("hash" to sentAt + 3_600),
                    sparkUncertainSends = mapOf("hash" to sentAt),
                    sparkSendAttemptIds = mapOf("hash" to "attempt"),
                )
            ),
            clock,
        )
        whenever(sparkService.isConnected).thenReturn(true)
        now += 1.minutes
        whenever(sparkService.getInfo()).thenReturn(info(0uL).copy(lastSyncedAt = now.epochSeconds.toULong()))
        val failed = sentPayment(fees = 0).copy(
            id = "attempt",
            status = PaymentStatus.FAILED,
            timestamp = sentAt.toULong() + 5uL,
        )
        whenever(sparkService.listPayments()).thenReturn(listOf(failed))
        val sut = createSut(store)
        val events = mutableListOf<Event>()
        backgroundScope.launch { sut.nodeEvents.collect { events += it } }
        runCurrent()

        sut.start(0).getOrThrow()
        sparkEvents.emit(SdkEvent.Synced)
        advanceUntilIdle()
        // Spark's own callback for the payment can follow the reconnect.
        sparkEvents.emit(SdkEvent.PaymentFailed(failed))
        advanceUntilIdle()

        assertFalse("hash" in store.data.first().sparkUncertainSends)
        assertEquals(
            emptyList(),
            events.filter { it is Event.PaymentSuccessful || it is Event.PaymentFailed },
            "a payment settled while the app was closed was reported at launch",
        )
        verify(activityRepo, atLeastOnce()).upsertActivity(
            argThat { this is Activity.Lightning && v1.id == "hash" && v1.status == PaymentState.FAILED }
        )
    }

    @Test
    fun `a spark send its call returns as failed reports its failure once by its result`() = test {
        whenever(sparkService.getInfo()).thenReturn(info(10_000uL))
        whenever(sparkService.isConnected).thenReturn(true)
        val prepared = unexpiredPrepared()
        whenever(sparkService.prepareSend(any(), anyOrNull(), anyOrNull())).thenReturn(prepared)
        val failed = sentPayment(fees = 0).copy(status = PaymentStatus.FAILED, timestamp = now.epochSeconds.toULong())
        // Spark reports the failure during its send call, then returns the same payment as failed.
        whenever { sparkService.send(any(), anyOrNull()) }.doSuspendableAnswer {
            val own = failed.copy(id = it.getArgument(1))
            sparkEvents.emit(SdkEvent.PaymentFailed(own))
            own
        }
        val sut = createSut()
        sut.start(0).getOrThrow()
        val events = mutableListOf<Event>()
        backgroundScope.launch { sut.nodeEvents.collect { events += it } }
        runCurrent()

        val result = sut.payInvoice("lnbc1", 100uL)
        advanceUntilIdle()

        assertIs<SparkError.SendRefused>(result.exceptionOrNull())
        assertTrue(events.none { it is Event.PaymentFailed }, "the failure was reported twice")
        verify(activityRepo).upsertActivity(
            argThat { this is Activity.Lightning && v1.id == "hash" && v1.status == PaymentState.FAILED }
        )
    }

    @Test
    fun `a spark retry's own failure takes its details over an earlier attempt's failed row`() = test {
        whenever(sparkService.isSupported).thenReturn(true)
        whenever(sparkService.isConnected).thenReturn(true)
        whenever(sparkService.getInfo()).thenReturn(info(10_000uL).copy(lastSyncedAt = now.epochSeconds.toULong()))
        val prepared = unexpiredPrepared()
        whenever(sparkService.prepareSend(any(), anyOrNull(), anyOrNull())).thenReturn(prepared)
        whenever(sparkService.send(any(), anyOrNull())).thenAnswer { throw SdkException.Generic("timeout") }
        // The earlier attempt's failed row was saved; the retry's pending row never was.
        whenever { activityRepo.getActivity(eq("hash"), any()) }
            .thenReturn(Result.success(Activity.Lightning(storedSend(PaymentState.FAILED))))
        val sut = createSut()
        sut.start(0).getOrThrow()
        assertIs<PaymentPendingException>(sut.payInvoice("lnbc1", 100uL).exceptionOrNull())
        advanceUntilIdle()

        val retryAt = now.epochSeconds.toULong()
        val own = sentPayment(fees = 3).copy(id = sentKey(), status = PaymentStatus.FAILED, timestamp = retryAt)
        whenever(sparkService.listPayments()).thenReturn(listOf(own))
        sparkEvents.emit(SdkEvent.PaymentFailed(own))
        advanceUntilIdle()

        verify(activityRepo).upsertActivity(
            argThat {
                this is Activity.Lightning && v1.status == PaymentState.FAILED && v1.fee == 3uL &&
                    v1.timestamp == retryAt
            }
        )
    }

    @Test
    fun `a spark send held by an older build stays held past a listed failure until its invoice expires`() = test {
        val sentAt = now.epochSeconds
        // An older build kept the hold without the attempt's id.
        val store = CacheStore(
            InMemoryDataStore(
                AppCacheData(
                    sparkSendHashes = listOf("hash"),
                    sparkSendExpiries = mapOf("hash" to sentAt + 3_600),
                    sparkUncertainSends = mapOf("hash" to sentAt),
                )
            ),
            clock,
        )
        whenever(sparkService.isSupported).thenReturn(true)
        whenever(sparkService.isConnected).thenReturn(true)
        whenever(sparkService.getInfo()).thenAnswer { info(0uL).copy(lastSyncedAt = now.epochSeconds.toULong()) }
        val failed = sentPayment(fees = 0).copy(
            id = "some",
            status = PaymentStatus.FAILED,
            timestamp = sentAt.toULong(),
        )
        whenever(sparkService.listPayments()).thenReturn(listOf(failed))
        val sut = createSut(store)
        sut.start(0).getOrThrow()
        sparkEvents.emit(SdkEvent.Synced)
        advanceUntilIdle()

        assertEquals(SparkLightningSend.Found(PaymentStatus.PENDING, null), sut.lightningSend("hash"))

        now += 2.hours
        sparkEvents.emit(SdkEvent.Synced)
        advanceUntilIdle()

        assertFalse("hash" in store.data.first().sparkUncertainSends, "the hold outlived its invoice")
    }

    @Test
    fun `an older build's spark send refuses a retry while spark's synced list can't be read`() = test {
        // An older build sent the invoice under a random key, which a retry's key can't match.
        val store = CacheStore(InMemoryDataStore(AppCacheData(sparkSendHashes = listOf("hash"))), clock)
        whenever(sparkService.isSupported).thenReturn(true)
        whenever(sparkService.isConnected).thenReturn(true)
        whenever(sparkService.getInfo()).thenReturn(info(10_000uL).copy(lastSyncedAt = now.epochSeconds.toULong()))
        val prepared = unexpiredPrepared()
        whenever(sparkService.prepareSend(any(), anyOrNull(), anyOrNull())).thenReturn(prepared)
        val sut = createSut(store)
        sut.start(0).getOrThrow()
        sparkEvents.emit(SdkEvent.Synced)
        advanceUntilIdle()
        // Another device may have paid the invoice, which only Spark's list would show.
        whenever(sparkService.listPayments()).thenAnswer { throw SdkException.Generic("storage") }

        assertIs<SparkError.SendRefused>(sut.payInvoice("lnbc1", 100uL).exceptionOrNull())

        verify(sparkService, never()).send(any(), anyOrNull())
        assertFalse("hash" in store.data.first().sparkUncertainSends)
    }

    @Test
    fun `an older build's spark send refuses a retry before the first sync while the list can't be read`() = test {
        val store = CacheStore(InMemoryDataStore(AppCacheData(sparkSendHashes = listOf("hash"))), clock)
        whenever(sparkService.isSupported).thenReturn(true)
        whenever(sparkService.isConnected).thenReturn(true)
        // No wallet sync has succeeded yet, and Spark's local list can't be read either.
        whenever(sparkService.getInfo()).thenReturn(info(10_000uL).copy(lastSyncedAt = null))
        val prepared = unexpiredPrepared()
        whenever(sparkService.prepareSend(any(), anyOrNull(), anyOrNull())).thenReturn(prepared)
        val sut = createSut(store)
        sut.start(0).getOrThrow()
        advanceUntilIdle()
        whenever(sparkService.listPayments()).thenAnswer { throw SdkException.Generic("storage") }

        assertIs<SparkError.SendRefused>(sut.payInvoice("lnbc1", 100uL).exceptionOrNull())

        verify(sparkService, never()).send(any(), anyOrNull())
    }

    @Test
    fun `a spark send before spark's first sync skips an invoice its local list shows paid`() = test {
        whenever(sparkService.isSupported).thenReturn(true)
        whenever(sparkService.isConnected).thenReturn(true)
        whenever(sparkService.getInfo()).thenReturn(info(10_000uL).copy(lastSyncedAt = null))
        val prepared = unexpiredPrepared()
        whenever(sparkService.prepareSend(any(), anyOrNull(), anyOrNull())).thenReturn(prepared)
        whenever(sparkService.listPayments()).thenReturn(listOf(sentPayment(fees = 0)))
        val sut = createSut()
        sut.start(0).getOrThrow()
        advanceUntilIdle()

        assertEquals("hash", sut.payInvoice("lnbc1", 100uL).getOrThrow())

        verify(sparkService, never()).send(any(), anyOrNull())
    }

    @Test
    fun `a spark send goes out under its first attempt's key while spark's list can't be read`() = test {
        val store = CacheStore(InMemoryDataStore(AppCacheData()), clock)
        whenever(sparkService.isConnected).thenReturn(true)
        // No wallet sync has succeeded yet, as right after a restore, and Spark's local list can't be read either.
        whenever(sparkService.getInfo()).thenReturn(info(10_000uL).copy(lastSyncedAt = null))
        val prepared = unexpiredPrepared()
        whenever(sparkService.prepareSend(any(), anyOrNull(), anyOrNull())).thenReturn(prepared)
        val sent = sentPayment(fees = 0)
        whenever(sparkService.send(any(), anyOrNull())).thenReturn(sent)
        val sut = createSut(store)
        sut.start(0).getOrThrow()
        advanceUntilIdle()
        whenever(sparkService.listPayments()).thenAnswer { throw SdkException.Generic("storage") }

        assertEquals("hash", sut.payInvoice("lnbc1", 100uL).getOrThrow())

        // A payment an earlier attempt committed under this key comes back from Spark instead of paying again.
        assertEquals("hash-0", sentKey())
        assertEquals(0, store.data.first().sparkSendAttempts["hash"]?.attempt)
    }

    @Test
    fun `a spark retry that gets back a failure already reported is refused`() = test {
        whenever(sparkService.isConnected).thenReturn(true)
        whenever(sparkService.getInfo()).thenReturn(info(10_000uL).copy(lastSyncedAt = null))
        val prepared = unexpiredPrepared()
        whenever(sparkService.prepareSend(any(), anyOrNull(), anyOrNull())).thenReturn(prepared)
        val failed = sentPayment(fees = 0).copy(id = "hash-0", status = PaymentStatus.FAILED)
        whenever(sparkService.send(any(), anyOrNull())).thenReturn(failed)
        val store = CacheStore(InMemoryDataStore(AppCacheData()), clock)
        val sut = createSut(store)
        sut.start(0).getOrThrow()
        advanceUntilIdle()
        whenever(sparkService.listPayments()).thenAnswer { throw SdkException.Generic("storage") }
        sut.payInvoice("lnbc1", 100uL)

        // Spark's list still can't be read, so the retry keeps the failed attempt's key and gets its failure back.
        assertIs<SparkError.SendRefused>(sut.payInvoice("lnbc1", 100uL).exceptionOrNull())
    }

    @Test
    fun `a spark retry reuses its attempt's key until spark lists that attempt failed`() = test {
        whenever(sparkService.getInfo()).thenReturn(info(10_000uL))
        val kept = AppCacheData(sparkSendAttempts = mapOf("hash" to SparkSendAttempt(1, now.epochSeconds + 3_600)))
        val store = CacheStore(InMemoryDataStore(kept), clock)
        whenever(sparkService.isConnected).thenReturn(true)
        val prepared = unexpiredPrepared()
        whenever(sparkService.prepareSend(any(), anyOrNull(), anyOrNull())).thenReturn(prepared)
        val sent = sentPayment(fees = 0)
        whenever(sparkService.send(any(), anyOrNull())).thenReturn(sent)
        // The first attempt failed; the second one's outcome isn't listed.
        val failed = sentPayment(fees = 0).copy(id = "hash-0", status = PaymentStatus.FAILED)
        whenever(sparkService.listPayments()).thenReturn(listOf(failed))
        val sut = createSut(store)
        sut.start(0).getOrThrow()
        advanceUntilIdle()

        sut.payInvoice("lnbc1", 100uL).getOrThrow()

        assertEquals("hash-1", sentKey())
        assertEquals(1, store.data.first().sparkSendAttempts["hash"]?.attempt)
    }

    @Test
    fun `a spark retry under the same key at another amount is refused`() = test {
        whenever(sparkService.getInfo()).thenReturn(info(10_000uL))
        val attempt = SparkSendAttempt(0, now.epochSeconds + 3_600, 50uL)
        val store = CacheStore(InMemoryDataStore(AppCacheData(sparkSendAttempts = mapOf("hash" to attempt))), clock)
        whenever(sparkService.isConnected).thenReturn(true)
        val prepared = unexpiredPrepared()
        whenever(sparkService.prepareSend(any(), anyOrNull(), anyOrNull())).thenReturn(prepared)
        whenever(sparkService.listPayments()).thenReturn(emptyList())
        val sut = createSut(store)
        sut.start(0).getOrThrow()
        advanceUntilIdle()

        assertIs<SparkError.SendRefused>(sut.payInvoice("lnbc1", 100uL).exceptionOrNull())

        verify(sparkService, never()).send(any(), anyOrNull())
        assertEquals(50uL, store.data.first().sparkSendAttempts["hash"]?.amountSats)
    }

    @Test
    fun `a spark retry under the same key is refused when the invoice's amount differs from the kept one`() = test {
        whenever(sparkService.getInfo()).thenReturn(info(10_000uL))
        val attempt = SparkSendAttempt(0, now.epochSeconds + 3_600, 50uL)
        val store = CacheStore(InMemoryDataStore(AppCacheData(sparkSendAttempts = mapOf("hash" to attempt))), clock)
        whenever(sparkService.isConnected).thenReturn(true)
        val details = mock<Bolt11InvoiceDetails> {
            on { paymentHash } doReturn "hash"
            on { timestamp }.thenAnswer { now.epochSeconds }
            on { expiry }.thenAnswer { 3_600L }
            on { amountMsat } doReturn 100_000uL
        }
        val prepared = prepared(feeSats = 0uL).copy(paymentMethod = SendPaymentMethod.Bolt11Invoice(details, null, 0uL))
        whenever(sparkService.prepareSend(any(), anyOrNull(), anyOrNull())).thenReturn(prepared)
        whenever(sparkService.listPayments()).thenReturn(emptyList())
        val sut = createSut(store)
        sut.start(0).getOrThrow()
        advanceUntilIdle()

        assertIs<SparkError.SendRefused>(sut.payInvoice("lnbc1", null).exceptionOrNull())

        verify(sparkService, never()).send(any(), anyOrNull())
    }

    @Test
    fun `a spark retry at another amount goes out under the next key once spark lists its attempt failed`() = test {
        whenever(sparkService.getInfo()).thenReturn(info(10_000uL))
        val attempt = SparkSendAttempt(0, now.epochSeconds + 3_600, 50uL)
        val store = CacheStore(InMemoryDataStore(AppCacheData(sparkSendAttempts = mapOf("hash" to attempt))), clock)
        whenever(sparkService.isConnected).thenReturn(true)
        val prepared = unexpiredPrepared()
        whenever(sparkService.prepareSend(any(), anyOrNull(), anyOrNull())).thenReturn(prepared)
        whenever(sparkService.send(any(), anyOrNull())).thenReturn(sentPayment(fees = 0))
        val failed = sentPayment(fees = 0).copy(id = "hash-0", status = PaymentStatus.FAILED)
        whenever(sparkService.listPayments()).thenReturn(listOf(failed))
        val sut = createSut(store)
        sut.start(0).getOrThrow()
        advanceUntilIdle()

        sut.payInvoice("lnbc1", 100uL).getOrThrow()

        assertEquals("hash-1", sentKey())
        assertEquals(100uL, store.data.first().sparkSendAttempts["hash"]?.amountSats)
    }

    @Test
    fun `a spark retry takes the next attempt's key once spark lists its attempt failed`() = test {
        whenever(sparkService.getInfo()).thenReturn(info(10_000uL))
        val kept = AppCacheData(sparkSendAttempts = mapOf("hash" to SparkSendAttempt(0, now.epochSeconds + 3_600)))
        val store = CacheStore(InMemoryDataStore(kept), clock)
        whenever(sparkService.isConnected).thenReturn(true)
        val prepared = unexpiredPrepared()
        whenever(sparkService.prepareSend(any(), anyOrNull(), anyOrNull())).thenReturn(prepared)
        val sent = sentPayment(fees = 0)
        whenever(sparkService.send(any(), anyOrNull())).thenReturn(sent)
        val failed = sentPayment(fees = 0).copy(id = "hash-0", status = PaymentStatus.FAILED)
        whenever(sparkService.listPayments()).thenReturn(listOf(failed))
        val sut = createSut(store)
        sut.start(0).getOrThrow()
        advanceUntilIdle()

        sut.payInvoice("lnbc1", 100uL).getOrThrow()

        // A failed key can't send again, so the retry takes a new one.
        assertEquals("hash-1", sentKey())
        assertEquals(1, store.data.first().sparkSendAttempts["hash"]?.attempt)
    }

    @Test
    fun `a short balance under a reused spark key keeps the send held`() = test {
        whenever(sparkService.getInfo()).thenReturn(info(10_000uL))
        val kept = AppCacheData(sparkSendAttempts = mapOf("hash" to SparkSendAttempt(0, now.epochSeconds + 3_600)))
        val store = CacheStore(InMemoryDataStore(kept), clock)
        whenever(sparkService.isConnected).thenReturn(true)
        val prepared = unexpiredPrepared()
        whenever(sparkService.prepareSend(any(), anyOrNull(), anyOrNull())).thenReturn(prepared)
        // Spark picks leaves before the operators see the key, so the earlier attempt's transfer can't come back.
        whenever(sparkService.send(any(), anyOrNull())).thenAnswer { throw SdkException.InsufficientFunds(null) }
        val sut = createSut(store)
        sut.start(0).getOrThrow()
        advanceUntilIdle()

        assertIs<PaymentPendingException>(sut.payInvoice("lnbc1", 100uL).exceptionOrNull())

        assertEquals("hash-0", sentKey())
        assertTrue("hash" in store.data.first().sparkSendHashes, "the node could pay the invoice again")
        assertTrue("hash" in store.data.first().sparkUncertainSends)
    }

    @Test
    fun `a spark send retries under its key while spark can't select its leaves`() = test {
        whenever(sparkService.getInfo()).thenReturn(info(10_000uL))
        whenever(sparkService.isConnected).thenReturn(true)
        val prepared = unexpiredPrepared()
        whenever(sparkService.prepareSend(any(), anyOrNull(), anyOrNull())).thenReturn(prepared)
        val sent = sentPayment(fees = 0)
        var sends = 0
        whenever(sparkService.send(any(), anyOrNull())).thenAnswer {
            if (++sends == 1) throw leafSelectionFailure() else sent
        }
        val sut = createSut()
        sut.start(0).getOrThrow()
        advanceUntilIdle()

        assertEquals("hash", sut.payInvoice("lnbc1", 100uL).getOrThrow())

        val keys = argumentCaptor<String>().apply { verify(sparkService, times(2)).send(any(), capture()) }.allValues
        assertEquals(listOf("hash-0", "hash-0"), keys)
    }

    @Test
    fun `a spark send stops retrying its leaves once its deadline passes`() = test {
        whenever(sparkService.getInfo()).thenReturn(info(10_000uL))
        whenever(sparkService.isConnected).thenReturn(true)
        val prepared = unexpiredPrepared()
        whenever(sparkService.prepareSend(any(), anyOrNull(), anyOrNull())).thenReturn(prepared)
        val deadline = now + 1.minutes
        whenever(sparkService.send(any(), anyOrNull())).thenAnswer {
            now = deadline + 1.minutes
            throw leafSelectionFailure()
        }
        val sut = createSut(CacheStore(InMemoryDataStore(AppCacheData()), clock))
        sut.start(0).getOrThrow()
        advanceUntilIdle()

        val result = sut.payInvoice("lnbc1", 100uL, paymentDeadlineAt = deadline)

        assertIs<PaymentPendingException>(result.exceptionOrNull())

        verify(sparkService, times(1)).send(any(), anyOrNull())
    }

    @Test
    fun `a spark send stops retrying its leaves once the payment is no longer allowed`() = test {
        whenever(sparkService.getInfo()).thenReturn(info(10_000uL))
        whenever(sparkService.isConnected).thenReturn(true)
        val prepared = unexpiredPrepared()
        whenever(sparkService.prepareSend(any(), anyOrNull(), anyOrNull())).thenReturn(prepared)
        whenever(sparkService.send(any(), anyOrNull())).thenAnswer { throw leafSelectionFailure() }
        val sut = createSut(CacheStore(InMemoryDataStore(AppCacheData()), clock))
        sut.start(0).getOrThrow()
        advanceUntilIdle()
        var checks = 0

        // Allowed at the first check and at submission, refused at the retry.
        val result = sut.payInvoice("lnbc1", 100uL, onBeforeSend = { ++checks <= 2 })

        assertIs<PaymentPendingException>(result.exceptionOrNull())
        verify(sparkService, times(1)).send(any(), anyOrNull())
        assertEquals(3, checks)
    }

    @Test
    fun `a spark resend checks its deadline after its authorization check returns`() = test {
        whenever(sparkService.getInfo()).thenReturn(info(10_000uL))
        whenever(sparkService.isConnected).thenReturn(true)
        val prepared = unexpiredPrepared()
        whenever(sparkService.prepareSend(any(), anyOrNull(), anyOrNull())).thenReturn(prepared)
        whenever(sparkService.send(any(), anyOrNull())).thenAnswer { throw leafSelectionFailure() }
        val sut = createSut(CacheStore(InMemoryDataStore(AppCacheData()), clock))
        sut.start(0).getOrThrow()
        advanceUntilIdle()
        val deadline = now + 1.minutes
        var checks = 0

        // The retry's check returns allowed only after the deadline has passed.
        val result = sut.payInvoice("lnbc1", 100uL, paymentDeadlineAt = deadline, onBeforeSend = {
            if (++checks == 3) now = deadline + 1.minutes
            true
        })

        assertIs<PaymentPendingException>(result.exceptionOrNull())
        verify(sparkService, times(1)).send(any(), anyOrNull())
    }

    @Test
    fun `a spark send whose leaves spark can't select is held under a new key`() = test {
        whenever(sparkService.getInfo()).thenReturn(info(10_000uL))
        whenever(sparkService.isConnected).thenReturn(true)
        val prepared = unexpiredPrepared()
        whenever(sparkService.prepareSend(any(), anyOrNull(), anyOrNull())).thenReturn(prepared)
        whenever(sparkService.send(any(), anyOrNull())).thenAnswer { throw leafSelectionFailure() }
        val store = CacheStore(InMemoryDataStore(AppCacheData()), clock)
        val sut = createSut(store)
        sut.start(0).getOrThrow()
        advanceUntilIdle()

        assertIs<PaymentPendingException>(sut.payInvoice("lnbc1", 100uL).exceptionOrNull())

        verify(sparkService, times(4)).send(any(), anyOrNull())
        assertTrue("hash" in store.data.first().sparkUncertainSends)
    }

    @Test
    fun `a spark send held after a leaf failure keeps the node off its invoice after a sync`() = test {
        whenever(sparkService.isConnected).thenReturn(true)
        whenever(sparkService.getInfo()).thenReturn(info(10_000uL).copy(lastSyncedAt = null))
        val prepared = unexpiredPrepared()
        whenever(sparkService.prepareSend(any(), anyOrNull(), anyOrNull())).thenReturn(prepared)
        whenever(sparkService.send(any(), anyOrNull())).thenAnswer { throw leafSelectionFailure() }
        val store = CacheStore(InMemoryDataStore(AppCacheData()), clock)
        val sut = createSut(store)
        sut.start(0).getOrThrow()

        assertIs<PaymentPendingException>(sut.payInvoice("lnbc1", 100uL).exceptionOrNull())
        assertEquals(EarlierSend.Pending("hash"), sut.earlierLightningSend("lnbc1280n1send", "hash"))

        // The SDK may have selected leaves again after a committed transfer, which can stay unlisted after a sync.
        whenever(sparkService.getInfo()).thenReturn(info(10_000uL).copy(lastSyncedAt = now.epochSeconds.toULong() + 1u))
        whenever(sparkService.listPayments()).thenReturn(emptyList())
        sut.start(0).getOrThrow()
        advanceUntilIdle()
        assertEquals(EarlierSend.Pending("hash"), sut.earlierLightningSend("lnbc1280n1send", "hash"))
    }

    @Test
    fun `a paid spark send stays paid when its hold can't be removed from storage`() = test {
        whenever(sparkService.isConnected).thenReturn(true)
        whenever(sparkService.getInfo()).thenReturn(info(10_000uL).copy(lastSyncedAt = now.epochSeconds.toULong()))
        val prepared = unexpiredPrepared()
        whenever(sparkService.prepareSend(any(), anyOrNull(), anyOrNull())).thenReturn(prepared)
        whenever(sparkService.send(any(), anyOrNull())).thenReturn(sentPayment(fees = 0))
        whenever(cacheStore.removeSparkUncertainSend(any())).thenAnswer { throw IOException("disk full") }
        val sut = createSut()
        sut.start(0).getOrThrow()
        advanceUntilIdle()

        assertEquals("hash", sut.payInvoice("lnbc1", 100uL).getOrThrow())
    }

    @Test
    fun `a spark send refused before reaching spark is refused again on retry`() = test {
        whenever(sparkService.isConnected).thenReturn(true)
        whenever(sparkService.getInfo()).thenReturn(info(10_000uL).copy(lastSyncedAt = now.epochSeconds.toULong()))
        val prepared = unexpiredPrepared()
        whenever(sparkService.prepareSend(any(), anyOrNull(), anyOrNull())).thenReturn(prepared)
        whenever(sparkService.send(any(), anyOrNull())).thenAnswer {
            throw SdkException.InvalidInput("invoice has expired")
        }
        val store = CacheStore(InMemoryDataStore(AppCacheData()), clock)
        val sut = createSut(store)
        sut.start(0).getOrThrow()
        advanceUntilIdle()

        assertIs<SparkError.InvoiceExpired>(sut.payInvoice("lnbc1", 100uL).exceptionOrNull())
        assertFalse("hash" in store.data.first().sparkSendAttempts)

        assertIs<SparkError.InvoiceExpired>(sut.payInvoice("lnbc1", 100uL).exceptionOrNull())
        assertFalse("hash" in store.data.first().sparkUncertainSends)
    }

    @Test
    fun `a refused spark retry keeps the attempt spark listed failed before it`() = test {
        whenever(sparkService.getInfo()).thenReturn(info(10_000uL))
        val kept = AppCacheData(sparkSendAttempts = mapOf("hash" to SparkSendAttempt(0, now.epochSeconds + 3_600)))
        val store = CacheStore(InMemoryDataStore(kept), clock)
        whenever(sparkService.isConnected).thenReturn(true)
        val prepared = unexpiredPrepared()
        whenever(sparkService.prepareSend(any(), anyOrNull(), anyOrNull())).thenReturn(prepared)
        val firstFailed = sentPayment(fees = 0).copy(id = "hash-0", status = PaymentStatus.FAILED)
        whenever(sparkService.listPayments()).thenReturn(listOf(firstFailed))
        whenever(sparkService.send(any(), anyOrNull())).thenAnswer {
            throw SdkException.InvalidInput("invoice has expired")
        }
        val sut = createSut(store)
        sut.start(0).getOrThrow()
        advanceUntilIdle()

        assertIs<SparkError.InvoiceExpired>(sut.payInvoice("lnbc1", 100uL).exceptionOrNull())

        assertEquals("hash-1", sentKey())
        assertEquals(0, store.data.first().sparkSendAttempts["hash"]?.attempt)
    }

    @Test
    fun `leaves spark can't select under a reused spark key keep the send held`() = test {
        whenever(sparkService.getInfo()).thenReturn(info(10_000uL))
        val kept = AppCacheData(sparkSendAttempts = mapOf("hash" to SparkSendAttempt(0, now.epochSeconds + 3_600)))
        val store = CacheStore(InMemoryDataStore(kept), clock)
        whenever(sparkService.isConnected).thenReturn(true)
        val prepared = unexpiredPrepared()
        whenever(sparkService.prepareSend(any(), anyOrNull(), anyOrNull())).thenReturn(prepared)
        whenever(sparkService.send(any(), anyOrNull())).thenAnswer { throw leafSelectionFailure() }
        val sut = createSut(store)
        sut.start(0).getOrThrow()
        advanceUntilIdle()

        assertIs<PaymentPendingException>(sut.payInvoice("lnbc1", 100uL).exceptionOrNull())

        assertTrue("hash" in store.data.first().sparkSendHashes, "the node could pay the invoice again")
        assertTrue("hash" in store.data.first().sparkUncertainSends)
    }

    @Test
    fun `a short balance on a leaf retry keeps a new key's send held`() = test {
        whenever(sparkService.getInfo()).thenReturn(info(10_000uL))
        whenever(sparkService.isConnected).thenReturn(true)
        val prepared = unexpiredPrepared()
        whenever(sparkService.prepareSend(any(), anyOrNull(), anyOrNull())).thenReturn(prepared)
        var sends = 0
        // The first try may have committed a transfer that spent the leaves the retry then lacks.
        whenever(sparkService.send(any(), anyOrNull())).doSuspendableAnswer {
            if (++sends == 1) throw leafSelectionFailure()
            throw SdkException.InsufficientFunds(null)
        }
        val store = CacheStore(InMemoryDataStore(AppCacheData()), clock)
        val sut = createSut(store)
        sut.start(0).getOrThrow()
        advanceUntilIdle()

        assertIs<PaymentPendingException>(sut.payInvoice("lnbc1", 100uL).exceptionOrNull())

        assertTrue("hash" in store.data.first().sparkUncertainSends)
    }

    @Test
    fun `a spark send held after a leaf failure reports its failure at its invoice's expiry`() = test {
        whenever(sparkService.isSupported).thenReturn(true)
        whenever(sparkService.isConnected).thenReturn(true)
        whenever(sparkService.getInfo()).thenAnswer { info(10_000uL).copy(lastSyncedAt = now.epochSeconds.toULong()) }
        whenever(sparkService.listPayments()).thenReturn(emptyList())
        val prepared = unexpiredPrepared()
        whenever(sparkService.prepareSend(any(), anyOrNull(), anyOrNull())).thenReturn(prepared)
        whenever(sparkService.send(any(), anyOrNull())).thenAnswer { throw leafSelectionFailure() }
        val sut = createSut(CacheStore(InMemoryDataStore(AppCacheData()), clock))
        val events = mutableListOf<Event>()
        backgroundScope.launch { sut.nodeEvents.collect { events += it } }
        sut.start(0).getOrThrow()

        assertIs<PaymentPendingException>(sut.payInvoice("lnbc1", 100uL).exceptionOrNull())
        advanceUntilIdle()
        assertTrue(events.none { it is Event.PaymentFailed }, "a transfer the send committed can still go out")

        now += 2.hours
        sparkEvents.emit(SdkEvent.Synced)
        advanceUntilIdle()

        assertEquals("hash", assertIs<Event.PaymentFailed>(events.single()).paymentHash)
    }

    @Test
    fun `a spark retry of a send held after a leaf failure pays under its key`() = test {
        whenever(sparkService.isSupported).thenReturn(true)
        whenever(sparkService.isConnected).thenReturn(true)
        whenever(sparkService.getInfo()).thenAnswer { info(10_000uL).copy(lastSyncedAt = now.epochSeconds.toULong()) }
        whenever(sparkService.listPayments()).thenReturn(emptyList())
        val prepared = unexpiredPrepared()
        whenever(sparkService.prepareSend(any(), anyOrNull(), anyOrNull())).thenReturn(prepared)
        var sends = 0
        whenever(sparkService.send(any(), anyOrNull())).doSuspendableAnswer {
            if (++sends <= 4) throw leafSelectionFailure()
            sentPayment(fees = 0).copy(id = it.getArgument(1))
        }
        val sut = createSut(CacheStore(InMemoryDataStore(AppCacheData()), clock))
        val events = mutableListOf<Event>()
        backgroundScope.launch { sut.nodeEvents.collect { events += it } }
        sut.start(0).getOrThrow()
        assertIs<PaymentPendingException>(sut.payInvoice("lnbc1", 100uL).exceptionOrNull())

        assertEquals("hash", sut.payInvoice("lnbc1", 100uL).getOrThrow())
        runCurrent()

        val keys = argumentCaptor<String>().apply { verify(sparkService, times(5)).send(any(), capture()) }.allValues
        assertEquals(List(5) { "hash-0" }, keys)
        // A caller still waiting on the held send learns it paid.
        assertEquals(1, events.count { it is Event.PaymentSuccessful })
    }

    @Test
    fun `a spark retry of a held send at another amount is refused and keeps the send held`() = test {
        whenever(sparkService.isSupported).thenReturn(true)
        whenever(sparkService.isConnected).thenReturn(true)
        whenever(sparkService.getInfo()).thenAnswer { info(10_000uL).copy(lastSyncedAt = now.epochSeconds.toULong()) }
        whenever(sparkService.listPayments()).thenReturn(emptyList())
        val prepared = unexpiredPrepared()
        whenever(sparkService.prepareSend(any(), anyOrNull(), anyOrNull())).thenReturn(prepared)
        whenever(sparkService.send(any(), anyOrNull())).doSuspendableAnswer { throw leafSelectionFailure() }
        val store = CacheStore(InMemoryDataStore(AppCacheData()), clock)
        val sut = createSut(store)
        sut.start(0).getOrThrow()
        assertIs<PaymentPendingException>(sut.payInvoice("lnbc1", 100uL).exceptionOrNull())
        clearInvocations(sparkService)

        assertIs<SparkError.SendRefused>(sut.payInvoice("lnbc1", 200uL).exceptionOrNull())

        verify(sparkService, never()).send(any(), anyOrNull())
        assertTrue("hash" in store.data.first().sparkUncertainSends)
        assertEquals(100uL, store.data.first().sparkSendAttempts["hash"]?.amountSats)
    }

    @Test
    fun `a spark retry of a held send stopped by its deadline keeps the send held`() = test {
        whenever(sparkService.isSupported).thenReturn(true)
        whenever(sparkService.isConnected).thenReturn(true)
        whenever(sparkService.getInfo()).thenAnswer { info(10_000uL).copy(lastSyncedAt = now.epochSeconds.toULong()) }
        whenever(sparkService.listPayments()).thenReturn(emptyList())
        val prepared = unexpiredPrepared()
        whenever(sparkService.prepareSend(any(), anyOrNull(), anyOrNull())).thenReturn(prepared)
        whenever(sparkService.send(any(), anyOrNull())).doSuspendableAnswer { throw leafSelectionFailure() }
        val store = CacheStore(InMemoryDataStore(AppCacheData()), clock)
        val sut = createSut(store)
        sut.start(0).getOrThrow()
        assertIs<PaymentPendingException>(sut.payInvoice("lnbc1", 100uL).exceptionOrNull())

        val retry = sut.payInvoice(
            "lnbc1",
            100uL,
            paymentDeadlineAt = now + 1.minutes,
            onBeforeSend = {
                // The deadline passes while the retry is checked, so it never goes out.
                now += 2.minutes
                true
            },
        )

        assertIs<ServiceError.PaymentDeadlineExpired>(retry.exceptionOrNull())
        assertTrue("hash" in store.data.first().sparkUncertainSends)
        assertIs<PaymentPendingException>(sut.payInvoice("lnbc1", 100uL).exceptionOrNull())
    }

    @Test
    fun `a spark retry stopped by its deadline keeps a hold only saved before a restart`() = test {
        val store = CacheStore(
            InMemoryDataStore(
                AppCacheData(
                    sparkSendHashes = listOf("hash"),
                    sparkSendExpiries = mapOf("hash" to now.epochSeconds + 3_600),
                    sparkUncertainSends = mapOf("hash" to now.epochSeconds),
                    sparkSendAttemptIds = mapOf("hash" to "hash-0"),
                    sparkSendAttempts = mapOf("hash" to SparkSendAttempt(0, now.epochSeconds + 3_600)),
                )
            ),
            clock,
        )
        whenever(sparkService.isSupported).thenReturn(true)
        whenever(sparkService.isConnected).thenReturn(true)
        whenever(sparkService.getInfo()).thenAnswer { info(10_000uL).copy(lastSyncedAt = now.epochSeconds.toULong()) }
        whenever(sparkService.listPayments()).thenReturn(emptyList())
        val prepared = unexpiredPrepared()
        whenever(sparkService.prepareSend(any(), anyOrNull(), anyOrNull())).thenReturn(prepared)
        val sut = createSut(store)
        sut.start(0).getOrThrow()

        val retry = sut.payInvoice(
            "lnbc1",
            100uL,
            paymentDeadlineAt = now + 1.minutes,
            onBeforeSend = {
                now += 2.minutes
                true
            },
        )

        assertIs<ServiceError.PaymentDeadlineExpired>(retry.exceptionOrNull())
        verify(sparkService, never()).send(any(), anyOrNull())
        assertTrue("hash" in store.data.first().sparkUncertainSends)
        assertTrue("hash" in store.data.first().sparkSendHashes)
    }

    @Test
    fun `a spark retry of a held send spark lists failed never takes a new key before the hold settles`() = test {
        whenever(sparkService.isSupported).thenReturn(true)
        whenever(sparkService.isConnected).thenReturn(true)
        whenever(sparkService.getInfo()).thenAnswer { info(10_000uL).copy(lastSyncedAt = now.epochSeconds.toULong()) }
        whenever(sparkService.listPayments()).thenReturn(emptyList())
        val prepared = unexpiredPrepared()
        whenever(sparkService.prepareSend(any(), anyOrNull(), anyOrNull())).thenReturn(prepared)
        whenever(sparkService.send(any(), anyOrNull())).doSuspendableAnswer { throw leafSelectionFailure() }
        val sut = createSut(CacheStore(InMemoryDataStore(AppCacheData()), clock))
        sut.start(0).getOrThrow()
        assertIs<PaymentPendingException>(sut.payInvoice("lnbc1", 100uL).exceptionOrNull())
        val failed = sentPayment(fees = 0).copy(id = "hash-0", status = PaymentStatus.FAILED)
        whenever(sparkService.listPayments()).thenReturn(listOf(failed))

        assertIs<PaymentPendingException>(sut.payInvoice("lnbc1", 100uL).exceptionOrNull())

        verify(sparkService, never()).send(any(), eq("hash-1"))
    }

    @Test
    fun `keyed retries of a held spark send keep one poll of spark per interval`() = test {
        whenever(sparkService.isSupported).thenReturn(true)
        whenever(sparkService.isConnected).thenReturn(true)
        whenever(sparkService.getInfo()).thenAnswer { info(10_000uL).copy(lastSyncedAt = now.epochSeconds.toULong()) }
        whenever(sparkService.listPayments()).thenReturn(emptyList())
        val prepared = unexpiredPrepared()
        whenever(sparkService.prepareSend(any(), anyOrNull(), anyOrNull())).thenReturn(prepared)
        whenever(sparkService.send(any(), anyOrNull())).doSuspendableAnswer { throw leafSelectionFailure() }
        val sut = createSut(CacheStore(InMemoryDataStore(AppCacheData()), clock))
        sut.start(0).getOrThrow()
        repeat(3) { assertIs<PaymentPendingException>(sut.payInvoice("lnbc1", 100uL).exceptionOrNull()) }
        // Past the wait for the send screen to track the send, every poll started.
        advanceTimeBy(11.seconds)
        clearInvocations(sparkService)

        advanceTimeBy(30.seconds)

        verify(sparkService, times(1)).syncWallet()
    }

    @Test
    fun `a held spark send spark never recorded reports its failure at expiry after a restart`() = test {
        val sentAt = now.epochSeconds
        // The app saved the hold, then died before Spark recorded the send.
        val store = CacheStore(
            InMemoryDataStore(
                AppCacheData(
                    sparkSendHashes = listOf("hash"),
                    sparkSendExpiries = mapOf("hash" to sentAt + 3_600),
                    sparkUncertainSends = mapOf("hash" to sentAt),
                    sparkSendAttemptIds = mapOf("hash" to "attempt"),
                )
            ),
            clock,
        )
        whenever(sparkService.isSupported).thenReturn(true)
        whenever(sparkService.isConnected).thenReturn(true)
        whenever(sparkService.getInfo()).thenAnswer { info(0uL).copy(lastSyncedAt = now.epochSeconds.toULong()) }
        whenever(sparkService.listPayments()).thenReturn(emptyList())
        val sut = createSut(store)
        val events = mutableListOf<Event>()
        backgroundScope.launch { sut.nodeEvents.collect { events += it } }
        sut.start(0).getOrThrow()
        sparkEvents.emit(SdkEvent.Synced)
        advanceUntilIdle()

        now += 2.hours
        sparkEvents.emit(SdkEvent.Synced)
        advanceUntilIdle()

        assertEquals("hash", assertIs<Event.PaymentFailed>(events.single()).paymentHash)
    }

    @Test
    fun `a held spark send that came back without its invoice ends after a restart`() = test {
        val store = heldSendStore()
        whenever(sparkService.isSupported).thenReturn(true)
        whenever(sparkService.isConnected).thenReturn(true)
        whenever(sparkService.getInfo()).thenAnswer { info(0uL).copy(lastSyncedAt = now.epochSeconds.toULong()) }
        whenever(sparkService.listPayments()).thenReturn(emptyList())
        val sut = createSut(store)
        val events = mutableListOf<Event>()
        backgroundScope.launch { sut.nodeEvents.collect { events += it } }
        sut.start(0).getOrThrow()
        advanceUntilIdle()
        assertTrue(sut.isKeptSendOpen("hash"), "No row tells nothing")

        whenever(sparkService.listPayments()).thenReturn(listOf(returnedPayment()))
        sparkEvents.emit(SdkEvent.Synced)
        advanceUntilIdle()

        assertFalse(sut.isKeptSendOpen("hash"))
        assertEquals(SparkLightningSend.NotFound, sut.lightningSend("hash"))
        assertEquals("hash", assertIs<Event.PaymentFailed>(events.single()).paymentHash)
        verify(activityRepo).failPendingLightningSend("hash")
        verify(sparkService, never()).send(any(), anyOrNull())
    }

    @Test
    fun `a held spark send that came back ends its saved hold and hash at once or stays held`() = test {
        val saved = InMemoryDataStore(heldSendData())
        var isFull = false
        val states = mutableListOf<AppCacheData>()
        val store = CacheStore(
            object : DataStore<AppCacheData> by saved {
                override suspend fun updateData(transform: suspend (t: AppCacheData) -> AppCacheData): AppCacheData {
                    if (isFull) throw IOException("disk full")
                    return saved.updateData(transform).also { states += it }
                }
            },
            clock,
        )
        whenever(sparkService.isSupported).thenReturn(true)
        whenever(sparkService.isConnected).thenReturn(true)
        whenever(sparkService.getInfo()).thenAnswer { info(0uL).copy(lastSyncedAt = now.epochSeconds.toULong()) }
        whenever(sparkService.listPayments()).thenReturn(emptyList())
        val sut = createSut(store)
        val events = mutableListOf<Event>()
        backgroundScope.launch { sut.nodeEvents.collect { events += it } }
        sut.start(0).getOrThrow()
        advanceUntilIdle()

        whenever(sparkService.listPayments()).thenReturn(listOf(returnedPayment()))
        isFull = true
        sparkEvents.emit(SdkEvent.Synced)
        advanceUntilIdle()
        assertTrue(sut.holdsSend("hash"))
        assertEquals(emptyList(), events)

        isFull = false
        sparkEvents.emit(SdkEvent.Synced)
        advanceUntilIdle()
        assertFalse(sut.holdsSend("hash"))
        assertEquals("hash", assertIs<Event.PaymentFailed>(events.single()).paymentHash)
        assertFalse("hash" in saved.data.first().sparkSendHashes)
        assertTrue(states.none { ("hash" in it.sparkSendHashes) != ("hash" in it.sparkUncertainSends) })
    }

    @Test
    fun `a held spark send ends only on its own failed transfer`() = test {
        val own = returnedPayment()
        val listed = sentPayment(fees = 0)
        val open = mapOf(
            "Another transfer" to listOf(own.copy(id = "other")),
            "Pending" to listOf(own.copy(status = PaymentStatus.PENDING)),
            "Completed" to listOf(own.copy(status = PaymentStatus.COMPLETED)),
            "Received" to listOf(own.copy(paymentType = PaymentType.RECEIVE)),
            "Another kind" to listOf(own.copy(method = PaymentMethod.WITHDRAW)),
            "Listed twice" to listOf(own, own),
            "Another attempt pending" to listOf(own, listed.copy(id = "other", status = PaymentStatus.PENDING)),
        )
        for ((case, payments) in open) {
            val store = heldSendStore()
            whenever(sparkService.isSupported).thenReturn(true)
            whenever(sparkService.isConnected).thenReturn(true)
            whenever(sparkService.getInfo()).thenAnswer { info(0uL).copy(lastSyncedAt = now.epochSeconds.toULong()) }
            whenever(sparkService.listPayments()).thenReturn(payments)
            val sut = createSut(store)
            sut.start(0).getOrThrow()
            sparkEvents.emit(SdkEvent.Synced)
            advanceUntilIdle()

            assertTrue("hash" in store.data.first().sparkUncertainSends, case)
            val send = assertIs<SparkLightningSend.Found>(sut.lightningSend("hash"), case)
            assertEquals(PaymentStatus.PENDING, send.status, case)
        }
    }

    @Test
    fun `a held spark send that came back stays held while its row reads paid or can't be saved`() = test {
        val paid = Activity.Lightning(storedSend(PaymentState.SUCCEEDED))
        val cases = mapOf(
            "Paid" to (paid to Result.success(PaymentState.SUCCEEDED)),
            "Paid since" to (null to Result.success(PaymentState.SUCCEEDED)),
            "Not saved" to (null to Result.failure(AppError("Not saved"))),
        )
        val earlier = sentPayment(fees = 0).copy(id = "earlier", status = PaymentStatus.FAILED)
        val lists = listOf(listOf(returnedPayment()), listOf(earlier, returnedPayment()))
        for ((listing, entry) in lists.flatMap { list -> cases.entries.map { list to it } }) {
            val case = "${entry.key}, ${listing.size} listed"
            val (row, ended) = entry.value
            clearInvocations(activityRepo)
            val store = heldSendStore()
            whenever { activityRepo.getActivity(eq("hash"), any()) }.thenReturn(Result.success(row))
            whenever { activityRepo.failPendingLightningSend(any()) }.thenReturn(ended)
            whenever(sparkService.isSupported).thenReturn(true)
            whenever(sparkService.isConnected).thenReturn(true)
            whenever(sparkService.getInfo()).thenAnswer { info(0uL).copy(lastSyncedAt = now.epochSeconds.toULong()) }
            whenever(sparkService.listPayments()).thenReturn(listing)
            val sut = createSut(store)
            val events = mutableListOf<Event>()
            val collecting = backgroundScope.launch { sut.nodeEvents.collect { events += it } }
            sut.start(0).getOrThrow()
            sparkEvents.emit(SdkEvent.Synced)
            advanceUntilIdle()

            assertTrue("hash" in store.data.first().sparkUncertainSends, case)
            assertEquals(emptyList(), events, case)
            verify(activityRepo, if (row == null) atLeastOnce() else never()).failPendingLightningSend("hash")
            collecting.cancel()
        }
    }

    @Test
    fun `a spark retry that came back without its invoice ends after an earlier attempt failed`() = test {
        val store = heldSendStore()
        whenever(sparkService.isSupported).thenReturn(true)
        whenever(sparkService.isConnected).thenReturn(true)
        whenever(sparkService.getInfo()).thenAnswer { info(0uL).copy(lastSyncedAt = now.epochSeconds.toULong()) }
        val earlier = sentPayment(fees = 0).copy(id = "earlier", status = PaymentStatus.FAILED)
        whenever(sparkService.listPayments()).thenReturn(listOf(earlier))
        val sut = createSut(store)
        val events = mutableListOf<Event>()
        backgroundScope.launch { sut.nodeEvents.collect { events += it } }
        sut.start(0).getOrThrow()
        advanceUntilIdle()
        assertTrue("hash" in store.data.first().sparkUncertainSends)

        whenever(sparkService.listPayments()).thenReturn(listOf(earlier, returnedPayment()))
        sparkEvents.emit(SdkEvent.Synced)
        advanceUntilIdle()

        assertFalse("hash" in store.data.first().sparkUncertainSends)
        assertEquals("hash", assertIs<Event.PaymentFailed>(events.single()).paymentHash)
        verify(activityRepo).failPendingLightningSend("hash")
    }

    @Test
    fun `a retry of a spark send that came back waits for its row to end and takes the next key`() = test {
        val store = heldSendStore(attemptId = "hash-0")
        store.setSparkSendAttempt("hash", 0, 100uL, now.epochSeconds + 3_600, now.epochSeconds)
        whenever(sparkService.isSupported).thenReturn(true)
        whenever(sparkService.isConnected).thenReturn(true)
        whenever(sparkService.getInfo()).thenAnswer { info(10_000uL).copy(lastSyncedAt = now.epochSeconds.toULong()) }
        whenever(sparkService.listPayments()).thenReturn(emptyList())
        val prepared = unexpiredPrepared()
        whenever(sparkService.prepareSend(any(), anyOrNull(), anyOrNull())).thenReturn(prepared)
        whenever(sparkService.send(any(), anyOrNull()))
            .thenReturn(sentPayment(fees = 0).copy(id = "hash-1", status = PaymentStatus.PENDING))
        val rowEnds = CompletableDeferred<Unit>()
        whenever { activityRepo.failPendingLightningSend(any()) }.doSuspendableAnswer {
            rowEnds.await()
            Result.success(PaymentState.FAILED)
        }
        val sut = createSut(store)
        val events = mutableListOf<Event>()
        backgroundScope.launch { sut.nodeEvents.collect { events += it } }
        sut.start(0).getOrThrow()
        advanceUntilIdle()

        whenever(sparkService.listPayments()).thenReturn(listOf(returnedPayment().copy(id = "hash-0")))
        backgroundScope.launch { sparkEvents.emit(SdkEvent.Synced) }
        runCurrent()
        verify(activityRepo).failPendingLightningSend("hash")
        val retry = async { sut.payInvoice("lnbc1", 100uL) }
        runCurrent()
        verify(sparkService, never()).send(any(), anyOrNull())
        assertTrue("hash" in store.data.first().sparkUncertainSends)

        rowEnds.complete(Unit)
        advanceUntilIdle()
        retry.await().getOrThrow()
        sparkEvents.emit(SdkEvent.Synced)
        runCurrent()

        verify(sparkService, never()).send(any(), eq("hash-0"))
        verify(sparkService).send(any(), eq("hash-1"))
        assertTrue(sut.holdsSend("hash"), "The earlier send's return ended the retry's hold")
        verify(activityRepo).failPendingLightningSend("hash")
        assertEquals("hash", assertIs<Event.PaymentFailed>(events.single()).paymentHash)
    }

    @Test
    fun `a spark retry in its send call holds its invoice until its outcome is told`() = test {
        for ((status, held) in listOf(PaymentStatus.PENDING to true, PaymentStatus.FAILED to false)) {
            val store = CacheStore(InMemoryDataStore(AppCacheData()), clock)
            whenever(sparkService.isSupported).thenReturn(true)
            whenever(sparkService.isConnected).thenReturn(true)
            whenever(sparkService.getInfo()).thenAnswer {
                info(10_000uL).copy(lastSyncedAt = now.epochSeconds.toULong())
            }
            whenever(sparkService.listPayments()).thenReturn(emptyList())
            val prepared = unexpiredPrepared()
            whenever(sparkService.prepareSend(any(), anyOrNull(), anyOrNull())).thenReturn(prepared)
            val sent = CompletableDeferred<Payment>()
            whenever { sparkService.send(any(), anyOrNull()) }.doSuspendableAnswer { sent.await() }
            val sut = createSut(store)
            sut.start(0).getOrThrow()
            advanceUntilIdle()
            assertFalse(sut.holdsSend("hash"), "$status")

            val send = async { sut.payInvoice("lnbc1", 100uL) }
            runCurrent()
            assertTrue(sut.holdsSend("HASH"), "An earlier attempt's failure could end a send in Spark's call")

            sent.complete(sentPayment(fees = 0).copy(id = "hash-0", status = status))
            runCurrent()
            assertEquals(held, send.await().isSuccess, "$status")
            assertEquals(held, sut.holdsSend("hash"), "$status")
        }
    }

    @Test
    fun `a held spark send listed as paid is told paid before its hold ends`() = test {
        whenever(sparkService.isSupported).thenReturn(true)
        whenever(sparkService.isConnected).thenReturn(true)
        whenever(sparkService.getInfo()).thenAnswer { info(10_000uL).copy(lastSyncedAt = now.epochSeconds.toULong()) }
        val prepared = unexpiredPrepared()
        whenever(sparkService.prepareSend(any(), anyOrNull(), anyOrNull())).thenReturn(prepared)
        whenever(sparkService.send(any(), anyOrNull())).thenAnswer { throw SdkException.Generic("timeout") }
        val sut = createSut()
        sut.start(0).getOrThrow()
        assertIs<PaymentPendingException>(sut.payInvoice("lnbc1", 100uL).exceptionOrNull())
        assertTrue(sut.holdsSend("hash"))
        assertFalse(sut.isToldPaid("hash"))

        // Once the hold has ended, its report still waits for the list.
        val paid = sentPayment(fees = 0).copy(id = sentKey(), status = PaymentStatus.COMPLETED)
        whenever { sparkService.listPayments() }.doSuspendableAnswer {
            if (!sut.holdsSend("hash")) awaitCancellation()
            listOf(paid)
        }
        advanceUntilIdle()

        assertFalse(sut.holdsSend("hash"))
        assertTrue(sut.isToldPaid("hash"), "An earlier attempt's failure could end a paid send")
    }

    /** A wallet closed inside Spark's send call, which keeps the send of "hash" as [attemptId] in doubt. */
    @Test
    fun `a retry stays pending when the earlier spark send comes back while its list is read`() = test {
        val store = heldSendStore(attemptId = "hash-0")
        store.setSparkSendAttempt("hash", 0, 100uL, now.epochSeconds + 3_600, now.epochSeconds)
        whenever(sparkService.isSupported).thenReturn(true)
        whenever(sparkService.isConnected).thenReturn(true)
        whenever(sparkService.getInfo()).thenAnswer { info(10_000uL).copy(lastSyncedAt = now.epochSeconds.toULong()) }
        whenever(sparkService.listPayments()).thenReturn(emptyList())
        val prepared = unexpiredPrepared()
        whenever(sparkService.prepareSend(any(), anyOrNull(), anyOrNull())).thenReturn(prepared)
        whenever { activityRepo.failPendingLightningSend(any()) }.thenReturn(Result.success(PaymentState.FAILED))
        val sut = createSut(store)
        val events = mutableListOf<Event>()
        backgroundScope.launch { sut.nodeEvents.collect { events += it } }
        sut.start(0).getOrThrow()
        advanceUntilIdle()

        val listRead = CompletableDeferred<Unit>()
        var isRetryReading = true
        whenever { sparkService.listPayments() }.doSuspendableAnswer {
            if (isRetryReading) {
                isRetryReading = false
                listRead.await()
            }
            listOf(returnedPayment().copy(id = "hash-0"))
        }
        val retry = async { sut.payInvoice("lnbc1", 100uL) }
        runCurrent()
        sparkEvents.emit(SdkEvent.Synced)
        runCurrent()
        assertEquals("hash", assertIs<Event.PaymentFailed>(events.single()).paymentHash)
        listRead.complete(Unit)
        advanceUntilIdle()

        assertIs<PaymentPendingException>(retry.await().exceptionOrNull())
        verify(sparkService, never()).send(any(), anyOrNull())
        assertFalse(sut.holdsSend("hash"))
    }

    @Test
    fun `a spark send listed as pending stays pending when a later list lacks it`() = test {
        val store = CacheStore(InMemoryDataStore(AppCacheData()), clock)
        whenever(sparkService.isSupported).thenReturn(true)
        whenever(sparkService.isConnected).thenReturn(true)
        whenever(sparkService.getInfo()).thenAnswer { info(10_000uL).copy(lastSyncedAt = now.epochSeconds.toULong()) }
        whenever(sparkService.listPayments()).thenReturn(emptyList())
        val prepared = unexpiredPrepared()
        whenever(sparkService.prepareSend(any(), anyOrNull(), anyOrNull())).thenReturn(prepared)
        val sut = createSut(store)
        sut.start(0).getOrThrow()
        advanceUntilIdle()

        val pending = sentPayment(fees = 0).copy(id = "random-id", status = PaymentStatus.PENDING)
        whenever(sparkService.listPayments()).thenReturn(listOf(pending), emptyList())
        val error = sut.payInvoice("lnbc1", 100uL).exceptionOrNull()

        assertIs<PaymentPendingException>(error, "A payment Spark listed as pending was forgotten")
        verify(sparkService, never()).send(any(), anyOrNull())
    }

    @Test
    fun `a held spark send stays pending when Spark listed another one as pending`() = test {
        val store = heldSendStore(attemptId = "hash-0")
        store.setSparkSendAttempt("hash", 0, 100uL, now.epochSeconds + 3_600, now.epochSeconds)
        whenever(sparkService.isSupported).thenReturn(true)
        whenever(sparkService.isConnected).thenReturn(true)
        whenever(sparkService.getInfo()).thenAnswer { info(10_000uL).copy(lastSyncedAt = now.epochSeconds.toULong()) }
        whenever(sparkService.listPayments()).thenReturn(emptyList())
        val prepared = unexpiredPrepared()
        whenever(sparkService.prepareSend(any(), anyOrNull(), anyOrNull())).thenReturn(prepared)
        val sut = createSut(store)
        sut.start(0).getOrThrow()
        advanceUntilIdle()

        val pending = sentPayment(fees = 0).copy(id = "random-id", status = PaymentStatus.PENDING)
        whenever(sparkService.listPayments()).thenReturn(listOf(pending), emptyList())
        val error = sut.payInvoice("lnbc1", 100uL).exceptionOrNull()

        assertIs<PaymentPendingException>(error, "A payment Spark listed as pending was forgotten")
        verify(sparkService, never()).send(any(), anyOrNull())
        assertTrue(sut.holdsSend("hash"))
    }

    @Test
    fun `a held spark send reads as paid once a list showed another one paid`() = test {
        val store = heldSendStore(attemptId = "hash-0")
        store.setSparkSendAttempt("hash", 0, 100uL, now.epochSeconds + 3_600, now.epochSeconds)
        whenever(sparkService.isSupported).thenReturn(true)
        whenever(sparkService.isConnected).thenReturn(true)
        whenever(sparkService.getInfo()).thenAnswer { info(10_000uL).copy(lastSyncedAt = now.epochSeconds.toULong()) }
        whenever(sparkService.listPayments()).thenReturn(emptyList())
        val prepared = unexpiredPrepared()
        whenever(sparkService.prepareSend(any(), anyOrNull(), anyOrNull())).thenReturn(prepared)
        val sut = createSut(store)
        sut.start(0).getOrThrow()
        advanceUntilIdle()

        val paid = sentPayment(fees = 0).copy(id = "random-id")
        whenever(sparkService.listPayments()).thenReturn(emptyList(), listOf(paid), emptyList())
        assertEquals("hash", sut.payInvoice("lnbc1", 100uL).getOrThrow())
        verify(sparkService, never()).send(any(), anyOrNull())

        // A list read after it can lack the paid one again.
        assertTrue(sut.isToldPaid("hash"), "The paid send was forgotten")
    }

    @Test
    fun `a retry stays pending when a later list shows another send pending`() = test {
        val store = CacheStore(InMemoryDataStore(AppCacheData()), clock)
        whenever(sparkService.isSupported).thenReturn(true)
        whenever(sparkService.isConnected).thenReturn(true)
        whenever(sparkService.getInfo()).thenAnswer { info(10_000uL).copy(lastSyncedAt = now.epochSeconds.toULong()) }
        whenever(sparkService.listPayments()).thenReturn(emptyList())
        val prepared = unexpiredPrepared()
        whenever(sparkService.prepareSend(any(), anyOrNull(), anyOrNull())).thenReturn(prepared)
        val sut = createSut(store)
        sut.start(0).getOrThrow()
        advanceUntilIdle()

        val failed = sentPayment(fees = 0).copy(id = "hash-0", status = PaymentStatus.FAILED)
        val pending = failed.copy(id = "random-id", status = PaymentStatus.PENDING)
        whenever(sparkService.listPayments()).thenReturn(listOf(failed), listOf(failed, pending))
        val error = sut.payInvoice("lnbc1", 100uL).exceptionOrNull()

        assertIs<PaymentPendingException>(error)
        verify(sparkService, never()).send(any(), anyOrNull())
    }

    @Test
    fun `a retry reads as paid when a later list shows another send paid`() = test {
        val store = CacheStore(InMemoryDataStore(AppCacheData()), clock)
        whenever(sparkService.isSupported).thenReturn(true)
        whenever(sparkService.isConnected).thenReturn(true)
        whenever(sparkService.getInfo()).thenAnswer { info(10_000uL).copy(lastSyncedAt = now.epochSeconds.toULong()) }
        whenever(sparkService.listPayments()).thenReturn(emptyList())
        val prepared = unexpiredPrepared()
        whenever(sparkService.prepareSend(any(), anyOrNull(), anyOrNull())).thenReturn(prepared)
        val sut = createSut(store)
        sut.start(0).getOrThrow()
        advanceUntilIdle()

        val failed = sentPayment(fees = 0).copy(id = "hash-0", status = PaymentStatus.FAILED)
        whenever(sparkService.listPayments())
            .thenReturn(listOf(failed), listOf(failed, sentPayment(fees = 0).copy(id = "random-id")))

        assertEquals("hash", sut.payInvoice("lnbc1", 100uL).getOrThrow())
        verify(sparkService, never()).send(any(), anyOrNull())

        // A list read after it can lack the paid one again.
        assertTrue(sut.isToldPaid("hash"), "The paid send was forgotten")
    }

    @Test
    fun `a retry sends nothing when the invoice is paid right before it goes out and no list shows it`() = test {
        val store = heldSendStore(attemptId = "hash-0")
        store.setSparkSendAttempt("hash", 0, 100uL, now.epochSeconds + 3_600, now.epochSeconds)
        whenever(sparkService.isSupported).thenReturn(true)
        whenever(sparkService.isConnected).thenReturn(true)
        whenever(sparkService.getInfo()).thenAnswer { info(10_000uL).copy(lastSyncedAt = now.epochSeconds.toULong()) }
        whenever(sparkService.listPayments()).thenReturn(emptyList())
        val prepared = unexpiredPrepared()
        whenever(sparkService.prepareSend(any(), anyOrNull(), anyOrNull())).thenReturn(prepared)
        val sut = createSut(store)
        sut.start(0).getOrThrow()
        advanceUntilIdle()

        val authorization = CompletableDeferred<Boolean>()
        val retry = async { sut.payInvoice("lnbc1", 100uL, onBeforeSend = { authorization.await() }) }
        runCurrent()
        sparkEvents.emit(SdkEvent.PaymentSucceeded(sentPayment(fees = 0).copy(id = "hash-1")))
        runCurrent()
        assertFalse(sut.holdsSend("hash"))
        authorization.complete(true)
        advanceUntilIdle()

        assertEquals("hash", retry.await().getOrThrow(), "A paid invoice doesn't read as paid")
        assertTrue(sut.isToldPaid("hash"))
        verify(sparkService, never()).send(any(), anyOrNull())
    }

    @Test
    fun `a retry stays pending when the earlier spark send comes back right before it goes out`() = test {
        val store = heldSendStore(attemptId = "hash-0")
        store.setSparkSendAttempt("hash", 0, 100uL, now.epochSeconds + 3_600, now.epochSeconds)
        whenever(sparkService.isSupported).thenReturn(true)
        whenever(sparkService.isConnected).thenReturn(true)
        whenever(sparkService.getInfo()).thenAnswer { info(10_000uL).copy(lastSyncedAt = now.epochSeconds.toULong()) }
        whenever(sparkService.listPayments()).thenReturn(emptyList())
        val prepared = unexpiredPrepared()
        whenever(sparkService.prepareSend(any(), anyOrNull(), anyOrNull())).thenReturn(prepared)
        whenever { activityRepo.failPendingLightningSend(any()) }.thenReturn(Result.success(PaymentState.FAILED))
        val sut = createSut(store)
        val events = mutableListOf<Event>()
        backgroundScope.launch { sut.nodeEvents.collect { events += it } }
        sut.start(0).getOrThrow()
        advanceUntilIdle()

        whenever(sparkService.listPayments()).thenReturn(listOf(returnedPayment().copy(id = "hash-0")))
        val authorization = CompletableDeferred<Boolean>()
        val retry = async { sut.payInvoice("lnbc1", 100uL, onBeforeSend = { authorization.await() }) }
        runCurrent()
        sparkEvents.emit(SdkEvent.Synced)
        runCurrent()
        assertEquals("hash", assertIs<Event.PaymentFailed>(events.single()).paymentHash)
        authorization.complete(true)
        advanceUntilIdle()

        assertIs<PaymentPendingException>(retry.await().exceptionOrNull())
        verify(sparkService, never()).send(any(), anyOrNull())
        assertFalse(sut.holdsSend("hash"))
    }

    @Test
    fun `a send that came back before its retry was told as pending is found as failed until the next one`() = test {
        val sut = startedForRetry(keyedSendStore())
        val authorization = CompletableDeferred<Boolean>()
        val retry = async { sut.payInvoice("lnbc1", 100uL, onBeforeSend = { authorization.await() }) }
        runCurrent()
        whenever(sparkService.listPayments()).thenReturn(listOf(returnedPayment().copy(id = "hash-0")))
        sparkEvents.emit(SdkEvent.Synced)
        runCurrent()
        authorization.complete(true)
        advanceUntilIdle()
        assertIs<PaymentPendingException>(retry.await().exceptionOrNull())

        assertEquals("hash", assertIs<Event.PaymentFailed>(sut.settledSendEvent("hash")).paymentHash)

        val sent = CompletableDeferred<Payment>()
        whenever { sparkService.send(any(), anyOrNull()) }.doSuspendableAnswer { sent.await() }
        val next = async { sut.payInvoice("lnbc1", 100uL) }
        runCurrent()
        verify(sparkService).send(any(), eq("hash-1"))
        assertNull(sut.settledSendEvent("hash"), "The next send is out")
        sent.complete(sentPayment(fees = 0).copy(id = "hash-1", status = PaymentStatus.PENDING))
        runCurrent()
        next.await().getOrThrow()
        assertNull(sut.settledSendEvent("hash"), "The next send is in doubt")
    }

    @Test
    fun `a send that came back says nothing of the watch's send of its invoice`() = test {
        val sut = startedForRetry(keyedSendStore())
        whenever(sparkService.listPayments()).thenReturn(listOf(returnedPayment().copy(id = "hash-0")))
        sparkEvents.emit(SdkEvent.Synced)
        runCurrent()
        assertIs<Event.PaymentFailed>(sut.settledSendEvent("hash"))

        watchGuards.sends = listOf(open("hash-1"))
        assertIs<PaymentPendingException>(sut.payInvoice("lnbc1", 100uL).exceptionOrNull())

        assertNull(sut.settledSendEvent("hash"))
        verify(sparkService, never()).send(any(), anyOrNull())
    }

    @Test
    fun `a send that came back fails nothing once the node's retry found the watch's send of its invoice`() = test {
        val sut = startedForRetry(keyedSendStore())
        whenever(sparkService.listPayments()).thenReturn(listOf(returnedPayment().copy(id = "hash-0")))
        sparkEvents.emit(SdkEvent.Synced)
        runCurrent()
        watchGuards.sends = listOf(open("hash-1"))

        assertEquals(EarlierSend.Pending("hash"), sut.earlierLightningSend("lnbc1280n1send", "hash"))
        assertNull(sut.settledSendEvent("hash"))

        // The watch's send ended, and Spark's list doesn't show how yet.
        watchGuards.sends = emptyList()
        assertNull(sut.settledSendEvent("hash"))
    }

    @Test
    fun `a send listed as failed fails nothing while the watch's send of its invoice is open`() = test {
        val sut = startedForRetry(CacheStore(InMemoryDataStore(AppCacheData()), clock))
        whenever(sparkService.listPayments()).thenReturn(listOf(failedAttempt()))
        watchGuards.sends = listOf(open("hash-1"))

        assertNull(sut.settledSendEvent("hash"))

        // Spark lists the watch's send as failed too.
        whenever(sparkService.listPayments()).thenReturn(listOf(failedAttempt(), failedAttempt().copy(id = "hash-1")))
        assertIs<Event.PaymentFailed>(sut.settledSendEvent("hash"))
    }

    private fun heldSendStore(attemptId: String = "attempt"): CacheStore =
        CacheStore(InMemoryDataStore(heldSendData(attemptId)), clock)

    private fun heldSendData(attemptId: String = "attempt"): AppCacheData {
        val sentAt = now.epochSeconds
        return AppCacheData(
            sparkSendHashes = listOf("hash"),
            sparkSendExpiries = mapOf("hash" to sentAt + 3_600),
            sparkUncertainSends = mapOf("hash" to sentAt),
            sparkSendAttemptIds = mapOf("hash" to attemptId),
        )
    }

    /** The send of [heldSendStore] as Spark lists one that came back before its provider took it. */
    private fun returnedPayment() =
        sentPayment(fees = 0).copy(id = "attempt", status = PaymentStatus.FAILED, details = null)

    @Test
    fun `a retry stays pending when its hold ends right before it goes out and no list shows why`() = test {
        val store = heldSendStore(attemptId = "hash-0")
        store.setSparkSendAttempt("hash", 0, 100uL, now.epochSeconds + 3_600, now.epochSeconds)
        whenever(sparkService.isSupported).thenReturn(true)
        whenever(sparkService.isConnected).thenReturn(true)
        whenever(sparkService.getInfo()).thenAnswer { info(10_000uL).copy(lastSyncedAt = now.epochSeconds.toULong()) }
        whenever(sparkService.listPayments()).thenReturn(emptyList())
        val prepared = unexpiredPrepared()
        whenever(sparkService.prepareSend(any(), anyOrNull(), anyOrNull())).thenReturn(prepared)
        whenever { activityRepo.failPendingLightningSend(any()) }.thenReturn(Result.success(PaymentState.FAILED))
        val sut = createSut(store)
        val events = mutableListOf<Event>()
        backgroundScope.launch { sut.nodeEvents.collect { events += it } }
        sut.start(0).getOrThrow()
        advanceUntilIdle()

        val authorization = CompletableDeferred<Boolean>()
        val retry = async { sut.payInvoice("lnbc1", 100uL, onBeforeSend = { authorization.await() }) }
        runCurrent()
        whenever(sparkService.listPayments()).thenReturn(listOf(returnedPayment().copy(id = "hash-0")))
        sparkEvents.emit(SdkEvent.Synced)
        runCurrent()
        whenever(sparkService.listPayments()).thenReturn(emptyList())
        assertEquals("hash", assertIs<Event.PaymentFailed>(events.single()).paymentHash)
        authorization.complete(true)
        advanceUntilIdle()

        assertIs<PaymentPendingException>(retry.await().exceptionOrNull(), "An unlisted end reads as failed")
        verify(sparkService, never()).send(any(), anyOrNull())
        assertFalse(sut.holdsSend("hash"))
    }

    /** A wallet started with [store], whose Spark lists no payment yet and can prepare the invoice of "hash" again. */
    private suspend fun TestScope.startedForRetry(store: CacheStore): SparkRepo {
        whenever(sparkService.isSupported).thenReturn(true)
        whenever(sparkService.isConnected).thenReturn(true)
        whenever(sparkService.getInfo()).thenAnswer { info(10_000uL).copy(lastSyncedAt = now.epochSeconds.toULong()) }
        doReturn(emptyList<Payment>()).whenever(sparkService).listPayments()
        whenever { activityRepo.failPendingLightningSend(any()) }.thenReturn(Result.success(PaymentState.FAILED))
        val prepared = unexpiredPrepared()
        whenever(sparkService.prepareSend(any(), anyOrNull(), anyOrNull())).thenReturn(prepared)
        val sut = createSut(store)
        sut.start(0).getOrThrow()
        advanceUntilIdle()
        return sut
    }

    /** The store of [heldSendStore] with its attempt's key, which a retry sends again. */
    private suspend fun keyedSendStore(): CacheStore = heldSendStore(attemptId = "hash-0").also {
        it.setSparkSendAttempt("hash", 0, 100uL, now.epochSeconds + 3_600, now.epochSeconds)
    }

    @Test
    fun `a send Spark lists as paid reads as paid without a key to retry it`() = test {
        val kept = mapOf(
            "Only its hash" to AppCacheData(
                sparkSendHashes = listOf("hash"),
                sparkSendExpiries = mapOf("hash" to now.epochSeconds + 3_600),
            ),
            "A hold without its key" to heldSendData(),
        )
        for ((case, data) in kept) {
            val sut = startedForRetry(CacheStore(InMemoryDataStore(data), clock))

            val paid = sentPayment(fees = 0).copy(id = "random-id")
            whenever(sparkService.listPayments()).thenReturn(emptyList(), listOf(paid), emptyList())
            assertEquals("hash", sut.payInvoice("lnbc1", 100uL).getOrNull(), case)

            // A list read after it can lack the paid one again.
            assertIs<Event.PaymentSuccessful>(sut.settledSendEvent("hash"), case)
            verify(sparkService, never()).send(any(), anyOrNull())
        }
    }

    @Test
    fun `a send the first list shows as paid stays paid whatever a later list shows`() = test {
        whenever(sparkService.getInfo()).thenReturn(info(10_000uL))
        for (case in listOf("A hold with its key", "A hold without its key", "Nothing")) {
            for (later in laterLists()) {
                val store = when (case) {
                    "A hold with its key" -> keyedSendStore()
                    "A hold without its key" -> heldSendStore()
                    else -> CacheStore(InMemoryDataStore(AppCacheData()), clock)
                }
                val sut = toldPaidByList(store, later)

                assertIs<Event.PaymentSuccessful>(sut.settledSendEvent("hash"), "$case, then $later")
                assertEquals("hash", sut.payInvoice("lnbc1", 100uL).getOrNull(), "$case, then $later")
                verify(sparkService, never()).send(any(), anyOrNull())
            }
        }
    }

    /** What Spark can list once it told the send as paid: only an earlier try, nothing, or no list at all. */
    private fun laterLists(): List<List<Payment>?> = listOf(listOf(failedAttempt()), emptyList(), null)

    private fun failedAttempt() = sentPayment(fees = 0).copy(id = "hash-0", status = PaymentStatus.FAILED)

    /** A wallet whose Spark listed the invoice of "hash" as paid once, as [ask] found, and now lists [later]. */
    private suspend fun TestScope.toldPaidByList(
        store: CacheStore,
        later: List<Payment>?,
        ask: suspend (SparkRepo) -> Unit = { assertEquals("hash", it.payInvoice("lnbc1", 100uL).getOrThrow()) },
    ): SparkRepo {
        val sut = startedForRetry(store)
        var listed: List<Payment>? = listOf(sentPayment(fees = 0).copy(id = "random-id"))
        whenever(sparkService.listPayments()).thenAnswer { listed ?: throw SdkException.Generic("unreadable") }
        ask(sut)
        listed = later
        return sut
    }

    private suspend fun assertNoFailedActivity(case: String) {
        val rows = argumentCaptor<Activity>().apply { verify(activityRepo, atLeast(0)).upsertActivity(capture()) }
        assertTrue(rows.allValues.none { (it as? Activity.Lightning)?.v1?.status == PaymentState.FAILED }, case)
    }

    @Test
    fun `a held send told as paid settles as paid once spark lists only its failure`() = test {
        whenever(sparkService.getInfo()).thenReturn(info(10_000uL))
        for (later in laterLists().filterNotNull()) {
            val store = keyedSendStore()
            val sut = toldPaidByList(store, later)
            val events = mutableListOf<Event>()
            backgroundScope.launch { sut.nodeEvents.collect { events += it } }
            assertEquals(PaymentStatus.COMPLETED, sut.lightningSendStatuses()?.get("hash")?.status, "$later")

            sparkEvents.emit(SdkEvent.Synced)
            runCurrent()

            assertEquals(PaymentState.SUCCEEDED, lastSavedState(), "$later")
            assertEquals(PaymentStatus.COMPLETED, sut.lightningSendStatuses()?.get("hash")?.status, "$later")
            assertFalse(sut.holdsSend("hash"), "$later")
            assertIs<Event.PaymentSuccessful>(events.single(), "$later")
            assertTrue("hash" in store.data.first().sparkSendHashes, "$later")
            assertNoFailedActivity("$later")
        }
    }

    private fun lastSavedState(): PaymentState? {
        val rows = argumentCaptor<Activity>()
        verifyBlocking(activityRepo, atLeast(0)) { upsertActivity(rows.capture()) }
        return (rows.allValues.lastOrNull() as? Activity.Lightning)?.v1?.status
    }

    /** Events of its own for the next wallet a test starts, so the ones before it read no list with it. */
    private fun ownSparkEvents() = MutableSharedFlow<SparkEvent>().also { whenever(sparkService.events).thenReturn(it) }

    /** Has only look number [paidLook] at Spark's list show "hash" paid, all others [listed]; returns their count. */
    private suspend fun listPaidOnce(paidLook: Int, listed: List<Payment>): () -> Int {
        var looks = 0
        val paid = sentPayment(fees = 0).copy(id = "random-id")
        doReturn(listed).whenever(sparkService).listPayments()
        whenever(sparkService.listPayments()).thenAnswer { if (++looks == paidLook) listOf(paid) else listed }
        return { looks }
    }

    @Test
    fun `a held send past its expiry that any one look shows paid ends as paid`() = test {
        whenever(sparkService.getInfo()).thenReturn(info(10_000uL))
        for (paidLook in 1..3) {
            val sparkEvents = ownSparkEvents()
            val (sut, events) = startUncertainSend()
            clearInvocations(sparkService, activityRepo)
            now += 2.hours
            stubSyncedAt(now)
            val looks = listPaidOnce(paidLook, emptyList())

            sparkEvents.emit(SdkEvent.Synced)
            runCurrent()

            assertTrue(looks() >= paidLook, "Look '$paidLook' was never taken")
            assertIs<Event.PaymentSuccessful>(events.single(), "Look '$paidLook'")
            assertFalse(sut.holdsSend("hash"), "Look '$paidLook'")
            assertEquals(PaymentState.SUCCEEDED, lastSavedState(), "Look '$paidLook'")
            assertEquals("hash", sut.payInvoice("lnbc1", 100uL).getOrNull(), "Look '$paidLook'")
            verify(sparkService, never()).send(any(), anyOrNull())
            now -= 2.hours
        }
    }

    @Test
    fun `a late failure of a send that any one look shows paid isn't told`() = test {
        whenever(sparkService.getInfo()).thenReturn(info(10_000uL))
        for (paidLook in 1..3) {
            val sparkEvents = ownSparkEvents()
            val (sut, events) = startUncertainSend()
            clearInvocations(sparkService, activityRepo)
            val looks = listPaidOnce(paidLook, listOf(failedAttempt()))

            sparkEvents.emit(SdkEvent.PaymentFailed(failedAttempt()))
            runCurrent()
            assertTrue(looks() >= paidLook, "Look '$paidLook' was never taken")
            assertEquals(emptyList(), events, "Look '$paidLook'")

            listPaidOnce(paidLook = 0, listOf(failedAttempt()))
            sparkEvents.emit(SdkEvent.Synced)
            runCurrent()

            assertIs<Event.PaymentSuccessful>(events.single(), "Look '$paidLook'")
            assertFalse(sut.holdsSend("hash"), "Look '$paidLook'")
            assertEquals(PaymentState.SUCCEEDED, lastSavedState(), "Look '$paidLook'")
            assertEquals("hash", sut.payInvoice("lnbc1", 100uL).getOrNull(), "Look '$paidLook'")
            verify(sparkService, never()).send(any(), anyOrNull())
        }
    }

    @Test
    fun `a send that any one look at launch shows paid isn't sent again`() = test {
        for (paidLook in 1..3) {
            val started = AppCacheData(
                sparkSendHashes = listOf("hash"),
                sparkSendExpiries = mapOf("hash" to now.epochSeconds + 3_600),
            )
            val store = CacheStore(InMemoryDataStore(started), clock)
            startedForRetry(store)
            clearInvocations(activityRepo)
            val sparkEvents = ownSparkEvents()
            val looks = listPaidOnce(paidLook, listOf(failedAttempt()))
            val sut = createSut(store)
            sut.start(0).getOrThrow()
            advanceUntilIdle()

            assertTrue(looks() >= paidLook, "Look '$paidLook' was never taken")
            assertEquals("hash", sut.payInvoice("lnbc1", 100uL).getOrNull(), "Look '$paidLook'")
            verify(sparkService, never()).send(any(), anyOrNull())
            sparkEvents.emit(SdkEvent.Synced)
            runCurrent()
            assertEquals(PaymentState.SUCCEEDED, lastSavedState(), "Look '$paidLook'")
        }
    }

    @Test
    fun `a payment that only a lookup saw is saved as paid and stays so for a quickpay`() = test {
        whenever(sparkService.getInfo()).thenReturn(info(10_000uL))
        val looksUpPayment: suspend (SparkRepo) -> Unit = {
            assertEquals(PaymentStatus.COMPLETED, assertIs<SparkLightningSend.Found>(it.lightningSend("hash")).status)
        }
        val asksAgain: suspend (SparkRepo) -> Unit = {
            assertEquals("hash", it.payInvoice("lnbc1", 100uL).getOrThrow())
        }
        for (ask in listOf(looksUpPayment, asksAgain)) {
            for (later in laterLists().filterNotNull()) {
                val sparkEvents = ownSparkEvents()
                val sut = toldPaidByList(CacheStore(InMemoryDataStore(AppCacheData()), clock), later, ask)
                clearInvocations(activityRepo)
                assertEquals(PaymentStatus.COMPLETED, sut.lightningSendStatuses()?.get("hash")?.status, "$later")
                assertEquals(true, sut.lightningSends()?.single()?.settled, "$later")

                sparkEvents.emit(SdkEvent.Synced)
                runCurrent()

                assertEquals(PaymentState.SUCCEEDED, lastSavedState(), "$later")
                assertNoFailedActivity("$later")
            }
        }

        // The next wallet saves and lists nothing of it.
        val sparkEvents = ownSparkEvents()
        val sut = toldPaidByList(CacheStore(InMemoryDataStore(AppCacheData()), clock), emptyList())
        connectionRecovery.withIdentityChange {}
        clearInvocations(activityRepo)
        sparkEvents.emit(SdkEvent.Synced)
        runCurrent()
        assertNull(lastSavedState())
        assertEquals(emptyMap(), sut.lightningSendStatuses())
    }

    @Test
    fun `a retry that is refused once its invoice was paid counts as paid`() = test {
        val paid = sentPayment(fees = 0).copy(id = "hash-1")
        for (lastCheck in 1..2) {
            for (isEvent in listOf(true, false)) {
                val case = "At check '$lastCheck', by an event: $isEvent"
                val sparkEvents = ownSparkEvents()
                val store = keyedSendStore()
                val sut = startedForRetry(store)
                val events = mutableListOf<Event>()
                backgroundScope.launch { sut.nodeEvents.collect { events += it } }
                clearInvocations(sparkService)
                var checks = 0
                val authorization = CompletableDeferred<Boolean>()
                val retry = async {
                    sut.payInvoice("lnbc1", 100uL, onBeforeSend = { ++checks < lastCheck || authorization.await() })
                }
                runCurrent()
                assertEquals(lastCheck, checks, case)
                if (!isEvent) whenever(sparkService.listPayments()).thenReturn(listOf(paid))
                sparkEvents.emit(if (isEvent) SdkEvent.PaymentSucceeded(paid) else SdkEvent.Synced)
                runCurrent()
                authorization.complete(false)
                advanceUntilIdle()

                assertEquals("hash", retry.await().getOrNull(), case)
                verify(sparkService, never()).send(any(), anyOrNull())
                assertFalse(sut.holdsSend("hash"), case)
                assertFalse("hash" in store.data.first().sparkUncertainSends, case)
                assertIs<Event.PaymentSuccessful>(events.single(), case)
            }
        }
    }

    @Test
    fun `a retry refused for its key or amount counts as paid once its invoice is known as paid`() = test {
        var isKeyLost = false
        whenever(sparkService.sendKey(any(), any())).thenAnswer {
            check(!isKeyLost) { "Spark is not connected" }
            "hash-0"
        }
        for ((losesKey, isPaid) in listOf(false to false, false to true, true to false, true to true)) {
            val case = "Loses its key: $losesKey, paid: $isPaid"
            isKeyLost = false
            val store = keyedSendStore()
            val sut = startedForRetry(store)
            val events = mutableListOf<Event>()
            backgroundScope.launch { sut.nodeEvents.collect { events += it } }
            clearInvocations(sparkService)
            val mark = sut.sendRecordMark()
            val authorization = CompletableDeferred<Boolean>()
            val sats = if (losesKey) 100uL else 200uL
            val retry = async { sut.payInvoice("lnbc1", sats, onBeforeSend = { authorization.await() }) }
            runCurrent()
            val paid = sentPayment(fees = 0).copy(id = "hash-0")
            if (isPaid) whenever(sparkService.listPayments()).thenReturn(listOf(paid))
            val status = if (isPaid) PaymentStatus.COMPLETED else PaymentStatus.PENDING
            assertEquals(status, sut.lightningSendStatuses()?.get("hash")?.status, case)
            isKeyLost = losesKey
            authorization.complete(true)
            runCurrent()

            val result = retry.await()
            if (isPaid) {
                assertEquals("hash", result.getOrNull(), case)
                assertIs<Event.PaymentSuccessful>(events.single(), case)
            } else {
                assertIs<SparkError.SendRefused>(result.exceptionOrNull(), case)
                assertEquals(emptyList(), events, case)
            }
            verify(sparkService, never()).send(any(), anyOrNull())
            assertEquals(!isPaid, sut.holdsSend("hash"), case)
            assertEquals(!isPaid, "hash" in store.data.first().sparkUncertainSends, case)
            assertEquals(100uL, store.data.first().sparkSendAttempts["hash"]?.amountSats, case)
            assertEquals(isPaid, sut.isPaidByEarlierSend("hash", mark), case)
        }
    }

    @Test
    fun `a refused retry of a wiped wallet isn't paid by the next wallet's payment`() = test {
        for (lastCheck in 1..2) {
            val sparkEvents = ownSparkEvents()
            val sut = startedForRetry(keyedSendStore())
            clearInvocations(sparkService)
            var checks = 0
            val authorization = CompletableDeferred<Boolean>()
            val retry = async {
                sut.payInvoice("lnbc1", 100uL, onBeforeSend = { ++checks < lastCheck || authorization.await() })
            }
            runCurrent()
            connectionRecovery.withIdentityChange { sut.wipe(0).getOrThrow() }
            sparkEvents.emit(SdkEvent.PaymentSucceeded(sentPayment(fees = 0).copy(id = "random-id")))
            runCurrent()
            assertTrue(sut.isToldPaid("hash"))
            authorization.complete(false)
            advanceUntilIdle()

            assertTrue(retry.await().isFailure, "At check '$lastCheck'")
            verify(sparkService, never()).send(any(), anyOrNull())
        }
    }

    @Test
    fun `a late failure of an earlier try takes nothing back from a send told as paid`() = test {
        for (later in laterLists()) {
            val store = keyedSendStore()
            val sut = startedForRetry(store)
            val events = mutableListOf<Event>()
            backgroundScope.launch { sut.nodeEvents.collect { events += it } }
            val sent = CompletableDeferred<Payment>()
            whenever { sparkService.send(any(), anyOrNull()) }.doSuspendableAnswer { sent.await() }
            val retry = async { sut.payInvoice("lnbc1", 100uL) }
            runCurrent()
            sparkEvents.emit(SdkEvent.PaymentSucceeded(sentPayment(fees = 0).copy(id = "hash-1")))
            runCurrent()
            sent.complete(failedAttempt())
            assertEquals("hash", retry.await().getOrThrow())
            whenever(sparkService.listPayments()).thenAnswer { later ?: throw SdkException.Generic("unreadable") }

            sparkEvents.emit(SdkEvent.PaymentFailed(failedAttempt()))
            runCurrent()

            assertIs<Event.PaymentSuccessful>(events.single(), "$later")
            assertTrue("hash" in store.data.first().sparkSendHashes, "$later")
            assertNoFailedActivity("$later")
        }
    }

    @Test
    fun `a send told as paid is paid for the node too`() = test {
        whenever(sparkService.getInfo()).thenReturn(info(10_000uL))
        for (later in laterLists()) {
            val sut = toldPaidByList(CacheStore(InMemoryDataStore(AppCacheData()), clock), later)
            assertEquals(EarlierSend.Paid("hash"), sut.earlierLightningSend("lnbc1280n1send", "hash"), "$later")
        }

        // Told while the node's check reads the list, which lacks it.
        val sut = startedForRetry(CacheStore(InMemoryDataStore(AppCacheData()), clock))
        val list = CompletableDeferred<List<Payment>>()
        whenever { sparkService.listPayments() }.doSuspendableAnswer { list.await() }
        val earlier = async { sut.earlierLightningSend("lnbc1280n1send", "hash") }
        runCurrent()
        sparkEvents.emit(SdkEvent.PaymentSucceeded(sentPayment(fees = 0).copy(id = "random-id")))
        runCurrent()
        list.complete(emptyList())
        assertEquals(EarlierSend.Paid("hash"), earlier.await())
    }

    @Test
    fun `a send that the node's check or a lookup of its event read as paid stays paid`() = test {
        whenever(sparkService.getInfo()).thenReturn(info(10_000uL))
        val checksForNode: suspend (SparkRepo) -> Unit = {
            assertEquals(EarlierSend.Paid("hash"), it.earlierLightningSend("lnbc1280n1send", "hash"))
        }
        val looksUpEvent: suspend (SparkRepo) -> Unit = {
            assertIs<Event.PaymentSuccessful>(it.settledSendEvent("hash"))
        }
        for (ask in listOf(checksForNode, looksUpEvent)) {
            for (later in laterLists()) {
                val sut = toldPaidByList(CacheStore(InMemoryDataStore(AppCacheData()), clock), later, ask)
                checksForNode(sut)
                looksUpEvent(sut)
            }
        }

        // The next wallet's payment isn't the outcome that a caller of the wiped one asked for.
        val sut = startedForRetry(CacheStore(InMemoryDataStore(AppCacheData()), clock))
        val list = CompletableDeferred<List<Payment>>()
        whenever { sparkService.listPayments() }.doSuspendableAnswer { list.await() }
        val earlier = async { sut.earlierLightningSend("lnbc1280n1send", "hash") }
        val settled = async { sut.settledSendEvent("hash") }
        val asked = async { sut.lightningSend("hash") }
        runCurrent()
        connectionRecovery.withIdentityChange {}
        list.complete(listOf(sentPayment(fees = 0).copy(id = "random-id")))
        assertEquals(EarlierSend.Pending("hash"), earlier.await())
        assertNull(settled.await())
        assertEquals(SparkLightningSend.Unavailable, asked.await())
        assertFalse(sut.isToldPaid("hash"))
    }

    @Test
    fun `a held send that settles as paid while the list can't be read is told once`() = test {
        whenever(sparkService.getInfo()).thenReturn(info(10_000uL))
        val sut = toldPaidByList(keyedSendStore(), later = null)
        val events = mutableListOf<Event>()
        backgroundScope.launch { sut.nodeEvents.collect { events += it } }

        // The failure of a try that isn't the held one has the hold settled by what is known of its invoice.
        sparkEvents.emit(SdkEvent.PaymentFailed(failedAttempt().copy(id = "other-id")))
        runCurrent()
        assertFalse(sut.holdsSend("hash"))
        assertIs<Event.PaymentSuccessful>(events.single())
        assertEquals(PaymentState.SUCCEEDED, lastSavedState())

        sparkEvents.emit(SdkEvent.PaymentSucceeded(sentPayment(fees = 0).copy(id = "random-id")))
        runCurrent()
        assertIs<Event.PaymentSuccessful>(events.single())
    }

    @Test
    fun `a retry whose payment comes without its details is told as paid`() = test {
        val sut = startedForRetry(keyedSendStore())
        val events = mutableListOf<Event>()
        backgroundScope.launch { sut.nodeEvents.collect { events += it } }
        whenever(sparkService.send(any(), anyOrNull()))
            .thenReturn(sentPayment(fees = 0).copy(id = "hash-0", details = null))

        assertEquals("hash", sut.payInvoice("lnbc1", 100uL).getOrThrow())
        runCurrent()

        assertEquals("hash", assertIs<Event.PaymentSuccessful>(events.single()).paymentHash)
        assertEquals(PaymentStatus.COMPLETED, sut.lightningSendStatuses()?.get("hash")?.status)
        assertEquals("hash", sut.payInvoice("lnbc1", 100uL).getOrThrow())
        verify(sparkService, times(1)).send(any(), anyOrNull())
    }

    @Test
    fun `a payment told with its details keeps them when its call returns without`() = test {
        val sut = startedForRetry(keyedSendStore())
        val paid = sentPayment(fees = 2).copy(id = "hash-0")
        whenever { sparkService.send(any(), anyOrNull()) }.doSuspendableAnswer {
            sparkEvents.emit(SdkEvent.PaymentSucceeded(paid))
            paid.copy(details = null)
        }

        assertEquals("hash", sut.payInvoice("lnbc1", 100uL).getOrThrow())
        runCurrent()

        val told = assertIs<Event.PaymentSuccessful>(sut.toldSuccess("hash"))
        assertEquals(2_000uL, told.feePaidMsat)
        assertNotNull(told.paymentPreimage)
    }

    @Test
    fun `a send a list shows as paid is only its own wallet's`() = test {
        val paid = sentPayment(fees = 0).copy(id = "random-id")
        // A retry reads the list three times before it goes out, and the wallet can be wiped during each.
        for (wipedRead in 1..3) {
            val sut = startedForRetry(keyedSendStore())
            val list = CompletableDeferred<List<Payment>>()
            var reads = 0
            whenever { sparkService.listPayments() }.doSuspendableAnswer {
                if (++reads == wipedRead) list.await() else emptyList()
            }
            val retry = async { sut.payInvoice("lnbc1", 100uL) }
            runCurrent()
            assertEquals(wipedRead, reads)
            connectionRecovery.withIdentityChange {}
            list.complete(listOf(paid))

            val result = retry.await()
            verify(sparkService, never()).send(any(), anyOrNull())
            assertIs<PaymentPendingException>(result.exceptionOrNull(), "Wiped during read $wipedRead")
            assertFalse(sut.isToldPaid("hash"), "Wiped during read $wipedRead")
        }

        val sut = toldPaidByList(keyedSendStore(), emptyList())
        assertTrue(sut.isToldPaid("hash"))
        connectionRecovery.withIdentityChange {}
        assertFalse(sut.isToldPaid("hash"))
        assertNull(sut.settledSendEvent("hash"))
        verify(sparkService, never()).send(any(), anyOrNull())
    }

    @Test
    fun `a retry wiped during a list read records and sends nothing even without a known payment`() = test {
        for (wipedRead in 1..3) {
            val store = keyedSendStore()
            val sut = startedForRetry(store)
            val mark = sut.sendRecordMark()
            val kept = store.data.first()
            val list = CompletableDeferred<List<Payment>>()
            var reads = 0
            whenever { sparkService.listPayments() }.doSuspendableAnswer {
                if (++reads == wipedRead) list.await() else emptyList()
            }

            val retry = async { sut.payInvoice("lnbc1", 100uL) }
            runCurrent()
            assertEquals(wipedRead, reads)
            connectionRecovery.withIdentityChange {}
            list.complete(emptyList())
            val result = retry.await()

            verify(sparkService, never()).send(any(), anyOrNull())
            assertEquals(mark, sut.sendRecordMark())
            assertEquals(kept.sparkSendAttempts, store.data.first().sparkSendAttempts)
            assertEquals(kept.sparkUncertainSends, store.data.first().sparkUncertainSends)
            assertIs<PaymentPendingException>(result.exceptionOrNull(), "Wiped during read $wipedRead")
        }
    }

    @Test
    fun `a wipe during authorization stops the send even when the next wallet has no payment`() = test {
        whenever { sparkService.send(any(), anyOrNull()) }.thenAnswer { throw leafSelectionFailure() }
        for (lastCheck in 1..3) {
            val sut = startedForRetry(keyedSendStore())
            clearInvocations(sparkService)
            val authorization = CompletableDeferred<Boolean>()
            var checks = 0
            val retry = async {
                sut.payInvoice("lnbc1", 100uL, onBeforeSend = { ++checks != lastCheck || authorization.await() })
            }
            advanceUntilIdle()
            assertEquals(lastCheck, checks)
            connectionRecovery.withIdentityChange {}
            authorization.complete(true)
            val result = retry.await()

            // Only the last case reached Spark before the wipe, and it must not select leaves again.
            verify(sparkService, times(if (lastCheck == 3) 1 else 0)).send(any(), anyOrNull())
            assertIs<PaymentPendingException>(result.exceptionOrNull(), "At check $lastCheck")
        }
    }

    @Test
    fun `a send of a wiped wallet isn't answered by the next wallet's payment of its invoice`() = test {
        val paid = SdkEvent.PaymentSucceeded(sentPayment(fees = 0).copy(id = "random-id"))
        suspend fun SparkRepo.payAsNextWallet() {
            connectionRecovery.withIdentityChange { wipe(0).getOrThrow() }
            sparkEvents.emit(paid)
            runCurrent()
            assertTrue(isToldPaid("hash"))
        }
        val sut = startedForRetry(keyedSendStore())
        val sent = CompletableDeferred<Payment>()
        whenever { sparkService.send(any(), anyOrNull()) }.doSuspendableAnswer { sent.await() }
        val sending = async { sut.payInvoice("lnbc1", 100uL) }
        runCurrent()
        sut.payAsNextWallet()
        sent.complete(sentPayment(fees = 0).copy(id = "hash-0", status = PaymentStatus.FAILED))
        assertIs<SparkError.SendRefused>(sending.await().exceptionOrNull(), "A failed send reads as paid")

        // One that didn't go out yet doesn't pay the invoice again either.
        for (lastCheck in listOf(2, 3)) {
            val next = startedForRetry(keyedSendStore())
            whenever(sparkService.send(any(), anyOrNull())).thenAnswer { throw leafSelectionFailure() }
            clearInvocations(sparkService)
            var checks = 0
            val authorization = CompletableDeferred<Boolean>()
            val authorizing = async {
                next.payInvoice("lnbc1", 100uL, onBeforeSend = { ++checks != lastCheck || authorization.await() })
            }
            advanceUntilIdle()
            assertEquals(lastCheck, checks)
            next.payAsNextWallet()
            authorization.complete(true)
            advanceUntilIdle()

            assertIs<PaymentPendingException>(authorizing.await().exceptionOrNull(), "At check '$lastCheck'")
            verify(sparkService, times(lastCheck - 2)).send(any(), anyOrNull())
        }
    }

    @Test
    fun `a send Spark told as paid during its call is paid and told once however its call ends`() = test {
        val own = sentPayment(fees = 0).copy(id = "hash-0")
        for (isRetry in listOf(true, false)) {
            for (ending in listOf("pending", "unclear", "expired")) {
                val case = "$ending, a retry: $isRetry"
                val store = if (isRetry) keyedSendStore() else CacheStore(InMemoryDataStore(AppCacheData()), clock)
                val sut = startedForRetry(store)
                val events = mutableListOf<Event>()
                val collecting = backgroundScope.launch { sut.nodeEvents.collect { events += it } }
                val sent = CompletableDeferred<Payment>()
                whenever { sparkService.send(any(), anyOrNull()) }.doSuspendableAnswer { sent.await() }
                val sending = async { sut.payInvoice("lnbc1", 100uL) }
                runCurrent()
                sparkEvents.emit(SdkEvent.PaymentSucceeded(own))
                runCurrent()
                when (ending) {
                    "pending" -> sent.complete(own.copy(status = PaymentStatus.PENDING))
                    "unclear" -> sent.completeExceptionally(SdkException.Generic("timeout"))
                    else -> sent.completeExceptionally(SdkException.InvalidInput("Invoice has expired"))
                }

                assertEquals("hash", sending.await().getOrNull(), case)
                assertFalse(sut.holdsSend("hash"), case)
                assertFalse("hash" in store.data.first().sparkUncertainSends, case)
                whenever(sparkService.listPayments()).thenReturn(listOf(own))
                sparkEvents.emit(SdkEvent.Synced)
                advanceUntilIdle()
                assertIs<Event.PaymentSuccessful>(events.single(), case)
                collecting.cancel()
            }
        }
    }

    @Test
    fun `a first send that only a list shows as paid during its call tells its success once`() = test {
        val own = sentPayment(fees = 0).copy(id = "hash-0")
        for (isWiped in listOf(false, true)) {
            for (ending in listOf("pending", "unclear", "completed", "stopped")) {
                val case = "$ending, wiped: $isWiped"
                val sparkEvents = ownSparkEvents()
                val sut = startedForRetry(CacheStore(InMemoryDataStore(AppCacheData()), clock))
                val events = mutableListOf<Event>()
                val collecting = backgroundScope.launch { sut.nodeEvents.collect { events += it } }
                val sent = CompletableDeferred<Payment>()
                whenever { sparkService.send(any(), anyOrNull()) }.doSuspendableAnswer { sent.await() }
                var checks = 0
                val lastCheck = CompletableDeferred<Boolean>()
                val sending = async {
                    sut.payInvoice("lnbc1", 100uL, onBeforeSend = { ++checks == 1 || lastCheck.await() })
                }
                runCurrent()
                assertEquals(2, checks, case)
                if (ending != "stopped") lastCheck.complete(true)
                runCurrent()
                whenever(sparkService.listPayments()).thenReturn(listOf(own))
                sparkEvents.emit(SdkEvent.Synced)
                runCurrent()
                assertTrue(sut.isToldPaid("hash"), case)
                if (isWiped) connectionRecovery.withIdentityChange { sut.wipe(0).getOrThrow() }
                when (ending) {
                    "pending" -> sent.complete(own.copy(status = PaymentStatus.PENDING))
                    "unclear" -> sent.completeExceptionally(SdkException.Generic("timeout"))
                    "completed" -> sent.complete(own)
                    else -> lastCheck.complete(false)
                }
                advanceUntilIdle()

                val result = sending.await()
                if (isWiped) {
                    assertEquals(emptyList(), events, case)
                } else {
                    assertEquals("hash", result.getOrNull(), case)
                    assertFalse(sut.holdsSend("hash"), case)
                    assertEquals("hash", assertIs<Event.PaymentSuccessful>(events.single(), case).paymentHash, case)

                    sparkEvents.emit(SdkEvent.PaymentSucceeded(own))
                    advanceUntilIdle()
                    assertEquals(1, events.size, "Its own event told it again, $case")
                }
                collecting.cancel()
            }
        }
    }

    @Test
    fun `a success tells whether an earlier send paid the invoice or the one just authorized`() = test {
        for (ending in listOf("stopped", "skipped", "sent")) {
            val sparkEvents = ownSparkEvents()
            val sut = startedForRetry(CacheStore(InMemoryDataStore(AppCacheData()), clock))
            val own = sentPayment(fees = 0).copy(id = "hash-0")
            val sent = CompletableDeferred<Payment>()
            whenever { sparkService.send(any(), anyOrNull()) }.doSuspendableAnswer { sent.await() }
            clearInvocations(sparkService)
            var mark: Long? = null
            val isEarlier = mutableListOf<Boolean>()
            val collecting = backgroundScope.launch {
                sut.nodeEvents.collect { isEarlier += sut.isPaidByEarlierSend("hash", assertNotNull(mark)) }
            }
            val lastCheck = CompletableDeferred<Boolean>()
            val sending = async {
                sut.payInvoice(
                    "lnbc1",
                    100uL,
                    onBeforeSend = {
                        val isFirst = mark == null
                        if (isFirst) mark = sut.sendRecordMark()
                        isFirst || lastCheck.await()
                    },
                )
            }
            runCurrent()
            if (ending == "sent") lastCheck.complete(true)
            runCurrent()
            val listed = if (ending == "sent") own else own.copy(id = "random-id")
            whenever(sparkService.listPayments()).thenReturn(listOf(listed))
            sparkEvents.emit(SdkEvent.Synced)
            runCurrent()
            lastCheck.complete(ending == "skipped")
            sent.complete(own)
            advanceUntilIdle()

            assertEquals("hash", sending.await().getOrNull(), ending)
            assertEquals(listOf(ending != "sent"), isEarlier, ending)
            verify(sparkService, times(if (ending == "sent") 1 else 0)).send(any(), anyOrNull())
            collecting.cancel()
        }
    }

    @Test
    fun `a paid send tells and saves the fee and preimage that its own answer lacks`() = test {
        val full = sentPayment(fees = 2).copy(id = "hash-0")
        val details = assertIs<PaymentDetails.Lightning>(full.details)
        val noPreimage = details.copy(htlcDetails = details.htlcDetails.copy(preimage = null))
        val sut = startedForRetry(CacheStore(InMemoryDataStore(AppCacheData()), clock))
        val events = mutableListOf<Event>()
        backgroundScope.launch { sut.nodeEvents.collect { events += it } }
        val sent = CompletableDeferred<Payment>()
        whenever { sparkService.send(any(), anyOrNull()) }.doSuspendableAnswer { sent.await() }
        val sending = async { sut.payInvoice("lnbc1", 100uL) }
        runCurrent()
        whenever(sparkService.listPayments()).thenReturn(listOf(full))
        sparkEvents.emit(SdkEvent.Synced)
        runCurrent()
        assertTrue(sut.isToldPaid("hash"))
        clearInvocations(activityRepo)

        sent.complete(full.copy(fees = BigInteger.ZERO, details = noPreimage))
        advanceUntilIdle()

        assertEquals("hash", sending.await().getOrNull())
        assertEquals(listOf<Event>(Event.PaymentSuccessful("hash", "hash", "preimage", 2_000uL)), events)
        val saved = argumentCaptor<Activity>()
        verifyBlocking(activityRepo, atLeastOnce()) { upsertActivity(saved.capture()) }
        for (activity in saved.allValues) {
            val row = assertIs<Activity.Lightning>(activity).v1
            assertEquals(2uL to "preimage", row.fee to row.preimage)
        }
    }

    @Test
    fun `a completed send whose event never comes is saved at the next refresh`() = test {
        val own = sentPayment(fees = 2).copy(id = "hash-0")
        for (later in listOf(emptyList(), listOf(own), listOf(own.copy(fees = BigInteger.ZERO)))) {
            val sparkEvents = ownSparkEvents()
            val sut = startedForRetry(CacheStore(InMemoryDataStore(AppCacheData()), clock))
            whenever(sparkService.send(any(), anyOrNull())).thenReturn(own)
            clearInvocations(activityRepo)
            assertEquals("hash", sut.payInvoice("lnbc1", 100uL).getOrThrow(), "$later")
            whenever(sparkService.listPayments()).thenReturn(later)

            sparkEvents.emit(SdkEvent.Synced)
            runCurrent()

            val saved = argumentCaptor<Activity>()
            verifyBlocking(activityRepo) { upsertActivity(saved.capture()) }
            val row = assertIs<Activity.Lightning>(saved.firstValue, "$later").v1
            assertEquals(PaymentState.SUCCEEDED, row.status, "$later")
            assertEquals(2uL, row.fee, "$later")
        }
    }

    @Test
    fun `a send told as paid keeps the fee and preimage that a later list lacks`() = test {
        val full = sentPayment(fees = 2)
        val details = assertIs<PaymentDetails.Lightning>(full.details)
        val noPreimage = details.copy(htlcDetails = details.htlcDetails.copy(preimage = null))
        val told = Event.PaymentSuccessful("hash", "hash", "preimage", 2_000uL)
        val lacking = listOf(
            full.copy(fees = BigInteger.ZERO),
            full.copy(details = noPreimage),
            full.copy(fees = BigInteger.ZERO, details = noPreimage),
        )
        for (listed in lacking) {
            val sparkEvents = ownSparkEvents()
            val sut = startedForRetry(CacheStore(InMemoryDataStore(AppCacheData()), clock))
            sparkEvents.emit(SdkEvent.PaymentSucceeded(full))
            runCurrent()
            whenever(sparkService.listPayments()).thenReturn(listOf(listed))
            sparkEvents.emit(SdkEvent.Synced)
            runCurrent()
            assertEquals(told, sut.toldSuccess("hash"), "$listed")
        }

        // One told without them takes them from a later list.
        val sparkEvents = ownSparkEvents()
        val sut = startedForRetry(CacheStore(InMemoryDataStore(AppCacheData()), clock))
        sparkEvents.emit(SdkEvent.PaymentSucceeded(lacking.last()))
        runCurrent()
        whenever(sparkService.listPayments()).thenReturn(listOf(full))
        sparkEvents.emit(SdkEvent.Synced)
        runCurrent()
        assertEquals(told, sut.toldSuccess("hash"))
    }

    @Test
    fun `a repeat at another amount tells what its own wallet's earlier payment sent`() = test {
        whenever(sparkService.getInfo()).thenReturn(info(10_000uL))
        val sut = toldPaidByList(CacheStore(InMemoryDataStore(AppCacheData()), clock), emptyList())
        assertEquals(128uL, sut.toldPaidSats("hash"))

        connectionRecovery.withIdentityChange {}
        assertNull(sut.toldPaidSats("hash"))
    }

    @Test
    fun `a retry sends nothing once its invoice is known as paid in the last check before the send`() = test {
        for (isEvent in listOf(true, false)) {
            val sut = startedForRetry(keyedSendStore())
            val events = mutableListOf<Event>()
            val collecting = backgroundScope.launch { sut.nodeEvents.collect { events += it } }
            whenever(sparkService.send(any(), anyOrNull()))
                .thenReturn(sentPayment(fees = 0).copy(id = "hash-0", status = PaymentStatus.FAILED))
            clearInvocations(sparkService)

            var checks = 0
            val authorization = CompletableDeferred<Boolean>()
            val retry = async {
                sut.payInvoice("lnbc1", 100uL, onBeforeSend = { ++checks == 1 || authorization.await() })
            }
            runCurrent()
            assertEquals(2, checks)
            val paid = sentPayment(fees = 0).copy(id = "hash-1")
            whenever(sparkService.listPayments()).thenReturn(listOf(paid))
            sparkEvents.emit(if (isEvent) SdkEvent.PaymentSucceeded(paid) else SdkEvent.Synced)
            runCurrent()
            authorization.complete(true)
            advanceUntilIdle()

            assertEquals("hash", retry.await().getOrNull(), "A paid invoice reads as not paid, by an event: $isEvent")
            verify(sparkService, never()).send(any(), anyOrNull())
            assertFalse(sut.holdsSend("hash"))
            // Whoever waits for the held send hears of it once.
            assertIs<Event.PaymentSuccessful>(events.single(), "By an event: $isEvent")
            collecting.cancel()
        }
    }

    @Test
    fun `a retry Spark had no leaves for isn't sent again once its invoice is paid`() = test {
        val sut = startedForRetry(keyedSendStore())
        val events = mutableListOf<Event>()
        backgroundScope.launch { sut.nodeEvents.collect { events += it } }
        whenever(sparkService.send(any(), anyOrNull())).thenAnswer { throw leafSelectionFailure() }

        var checks = 0
        val authorization = CompletableDeferred<Boolean>()
        val retry = async {
            sut.payInvoice("lnbc1", 100uL, onBeforeSend = { ++checks <= 2 || authorization.await() })
        }
        advanceUntilIdle()
        assertEquals(3, checks)
        sparkEvents.emit(SdkEvent.PaymentSucceeded(sentPayment(fees = 0).copy(id = "hash-1")))
        runCurrent()
        authorization.complete(true)
        advanceUntilIdle()

        assertEquals("hash", retry.await().getOrNull(), "A paid invoice reads as not paid")
        verify(sparkService, times(1)).send(any(), anyOrNull())
        assertFalse(sut.holdsSend("hash"))
        assertIs<Event.PaymentSuccessful>(events.single())
    }

    @Test
    fun `a retry that fails reads as paid when its invoice was paid during the send`() = test {
        val sut = startedForRetry(keyedSendStore())
        val events = mutableListOf<Event>()
        backgroundScope.launch { sut.nodeEvents.collect { events += it } }
        val sent = CompletableDeferred<Payment>()
        whenever { sparkService.send(any(), anyOrNull()) }.doSuspendableAnswer { sent.await() }

        val retry = async { sut.payInvoice("lnbc1", 100uL) }
        runCurrent()
        sparkEvents.emit(SdkEvent.PaymentSucceeded(sentPayment(fees = 0).copy(id = "hash-1")))
        runCurrent()
        sent.complete(sentPayment(fees = 0).copy(id = "hash-0", status = PaymentStatus.FAILED))
        advanceUntilIdle()

        assertEquals("hash", retry.await().getOrNull(), "A paid invoice reads as failed")
        assertIs<Event.PaymentSuccessful>(events.single())
    }

    @Test
    fun `a held spark send restored at launch reports its outcome once the node path asks for it again`() = test {
        val sentAt = now.epochSeconds
        val store = CacheStore(
            InMemoryDataStore(
                AppCacheData(
                    sparkSendHashes = listOf("hash"),
                    sparkSendExpiries = mapOf("hash" to sentAt + 3_600),
                    sparkUncertainSends = mapOf("hash" to sentAt),
                    sparkSendAttemptIds = mapOf("hash" to "attempt"),
                )
            ),
            clock,
        )
        whenever(sparkService.isSupported).thenReturn(true)
        whenever(sparkService.isConnected).thenReturn(true)
        val pending = sentPayment(fees = 0).copy(id = "attempt", status = PaymentStatus.PENDING)
        whenever(sparkService.listPayments()).thenReturn(listOf(pending))
        whenever(sparkService.getInfo()).thenReturn(info(0uL).copy(lastSyncedAt = now.epochSeconds.toULong()))
        val sut = createSut(store)
        val events = mutableListOf<Event>()
        backgroundScope.launch { sut.nodeEvents.collect { events += it } }
        sut.start(0).getOrThrow()
        advanceUntilIdle()

        // After the relaunch the channels can pay, so the node path asks for the invoice and waits on Spark's send.
        assertIs<EarlierSend.Pending>(sut.earlierLightningSend("lnbc1280n1send", "hash"))
        whenever(sparkService.listPayments()).thenReturn(listOf(pending.copy(status = PaymentStatus.COMPLETED)))
        now += 1.minutes
        whenever(sparkService.getInfo()).thenReturn(info(0uL).copy(lastSyncedAt = now.epochSeconds.toULong()))
        sparkEvents.emit(SdkEvent.Synced)
        advanceUntilIdle()

        assertEquals("hash", assertIs<Event.PaymentSuccessful>(events.single()).paymentHash)
    }

    @Test
    fun `spark's callback during the row write of a send settled while closed reports nothing`() = test {
        val sentAt = now.epochSeconds
        val store = CacheStore(
            InMemoryDataStore(
                AppCacheData(
                    sparkSendHashes = listOf("hash"),
                    sparkSendExpiries = mapOf("hash" to sentAt + 3_600),
                    sparkUncertainSends = mapOf("hash" to sentAt),
                    sparkSendAttemptIds = mapOf("hash" to "attempt"),
                )
            ),
            clock,
        )
        whenever(sparkService.isSupported).thenReturn(true)
        whenever(sparkService.isConnected).thenReturn(true)
        now += 1.minutes
        whenever(sparkService.getInfo()).thenReturn(info(0uL).copy(lastSyncedAt = now.epochSeconds.toULong()))
        val failed = sentPayment(fees = 0).copy(id = "attempt", status = PaymentStatus.FAILED)
        whenever(sparkService.listPayments()).thenReturn(listOf(failed))
        // The write of the settled row is still in progress when Spark's callback comes.
        val rowWrite = CompletableDeferred<Unit>()
        var writes = 0
        whenever { activityRepo.upsertActivity(any()) }.doSuspendableAnswer {
            if (writes++ == 1) rowWrite.await()
            Result.success(Unit)
        }
        val sut = createSut(store)
        val events = mutableListOf<Event>()
        backgroundScope.launch { sut.nodeEvents.collect { events += it } }
        val starting = launch { sut.start(0) }
        runCurrent()
        assertEquals(2, writes, "the settled row's write never started")

        sparkEvents.emit(SdkEvent.PaymentFailed(failed))
        runCurrent()
        rowWrite.complete(Unit)
        starting.join()
        advanceUntilIdle()

        assertEquals(
            emptyList(),
            events.filter { it is Event.PaymentSuccessful || it is Event.PaymentFailed },
            "a payment settled while the app was closed was reported at launch",
        )
    }

    @Test
    fun `a spark retry's own failure keeps its details through a failed activity write`() = test {
        whenever(sparkService.isSupported).thenReturn(true)
        whenever(sparkService.isConnected).thenReturn(true)
        whenever(sparkService.getInfo()).thenReturn(info(10_000uL).copy(lastSyncedAt = now.epochSeconds.toULong()))
        val prepared = unexpiredPrepared()
        whenever(sparkService.prepareSend(any(), anyOrNull(), anyOrNull())).thenReturn(prepared)
        whenever(sparkService.send(any(), anyOrNull())).thenAnswer { throw SdkException.Generic("timeout") }
        whenever { activityRepo.getActivity(eq("hash"), any()) }
            .thenReturn(Result.success(Activity.Lightning(storedSend(PaymentState.FAILED))))
        val sut = createSut(CacheStore(InMemoryDataStore(AppCacheData()), clock))
        sut.start(0).getOrThrow()
        assertIs<PaymentPendingException>(sut.payInvoice("lnbc1", 100uL).exceptionOrNull())
        advanceUntilIdle()
        val retryAt = now.epochSeconds.toULong()
        val own = sentPayment(fees = 3).copy(id = sentKey(), status = PaymentStatus.FAILED, timestamp = retryAt)
        whenever(sparkService.listPayments()).thenReturn(listOf(own))
        // The first write of the retry's failure fails.
        var writes = 0
        val saved = mutableListOf<LightningActivity>()
        whenever { activityRepo.upsertActivity(any()) }.doSuspendableAnswer {
            if (writes++ == 0) return@doSuspendableAnswer Result.failure(SdkException.Generic("storage"))
            (it.arguments[0] as? Activity.Lightning)?.let { row -> saved += row.v1 }
            Result.success(Unit)
        }
        sparkEvents.emit(SdkEvent.PaymentFailed(own))
        advanceUntilIdle()

        sparkEvents.emit(SdkEvent.Synced)
        advanceUntilIdle()

        val row = saved.last { it.id == "hash" }
        assertEquals(PaymentState.FAILED, row.status)
        assertEquals(3uL, row.fee)
        assertEquals(retryAt, row.timestamp)
    }

    @Test
    fun `a spark retry's own failure keeps its details through a failed write and a restart`() = test {
        whenever(sparkService.isSupported).thenReturn(true)
        whenever(sparkService.isConnected).thenReturn(true)
        whenever(sparkService.getInfo()).thenReturn(info(10_000uL).copy(lastSyncedAt = now.epochSeconds.toULong()))
        val prepared = unexpiredPrepared()
        whenever(sparkService.prepareSend(any(), anyOrNull(), anyOrNull())).thenReturn(prepared)
        whenever(sparkService.send(any(), anyOrNull())).thenAnswer { throw SdkException.Generic("timeout") }
        whenever { activityRepo.getActivity(eq("hash"), any()) }
            .thenReturn(Result.success(Activity.Lightning(storedSend(PaymentState.FAILED))))
        val store = CacheStore(InMemoryDataStore(AppCacheData()), clock)
        val sut = createSut(store)
        sut.start(0).getOrThrow()
        assertIs<PaymentPendingException>(sut.payInvoice("lnbc1", 100uL).exceptionOrNull())
        advanceUntilIdle()
        val retryAt = now.epochSeconds.toULong()
        val own = sentPayment(fees = 3).copy(id = sentKey(), status = PaymentStatus.FAILED, timestamp = retryAt)
        whenever(sparkService.listPayments()).thenReturn(listOf(own))
        whenever { activityRepo.upsertActivity(any()) }.thenReturn(Result.failure(SdkException.Generic("storage")))
        sparkEvents.emit(SdkEvent.PaymentFailed(own))
        advanceUntilIdle()

        // The app restarts before another refresh, so only the stored state knows whose failure it is.
        val saved = mutableListOf<LightningActivity>()
        whenever { activityRepo.upsertActivity(any()) }.doSuspendableAnswer {
            (it.arguments[0] as? Activity.Lightning)?.let { row -> saved += row.v1 }
            Result.success(Unit)
        }
        createSut(store).start(0).getOrThrow()
        advanceUntilIdle()

        val row = saved.last { it.id == "hash" }
        assertEquals(PaymentState.FAILED, row.status)
        assertEquals(3uL, row.fee)
        assertEquals(retryAt, row.timestamp)
        assertTrue(store.data.first().sparkUnsavedOwnFailures.isEmpty())
    }

    @Test
    fun `a cancelled spark send restored by a foreground restart reports its listed failure`() = test {
        whenever(sparkService.isSupported).thenReturn(true)
        whenever(sparkService.isConnected).thenReturn(true)
        whenever(sparkService.getInfo()).thenReturn(info(10_000uL).copy(lastSyncedAt = now.epochSeconds.toULong()))
        val prepared = unexpiredPrepared()
        whenever(sparkService.prepareSend(any(), anyOrNull(), anyOrNull())).thenReturn(prepared)
        whenever(sparkService.send(any(), anyOrNull())).doSuspendableAnswer { awaitCancellation() }
        val store = CacheStore(InMemoryDataStore(AppCacheData()), clock)
        val sut = createSut(store)
        val events = mutableListOf<Event>()
        backgroundScope.launch { sut.nodeEvents.collect { events += it } }
        sut.start(0).getOrThrow()
        val send = launch { sut.payInvoice("lnbc1", 100uL) }
        runCurrent()
        send.cancel()
        advanceUntilIdle()

        // The node restarts in the foreground in the same process, which starts Spark again while it stays connected.
        sut.start(0).getOrThrow()
        advanceUntilIdle()

        // Spark lists the send's own failure before its invoice expires, which only a muted restore would hide.
        val own = sentPayment(fees = 0).copy(id = sentKey(), status = PaymentStatus.FAILED)
        whenever(sparkService.listPayments()).thenReturn(listOf(own))
        now += 1.minutes
        whenever(sparkService.getInfo()).thenReturn(info(10_000uL).copy(lastSyncedAt = now.epochSeconds.toULong()))
        sparkEvents.emit(SdkEvent.Synced)
        advanceUntilIdle()

        assertFalse("hash" in store.data.first().sparkUncertainSends, "a cancelled send stayed held")
        assertEquals(
            1,
            events.count { it is Event.PaymentFailed },
            "a send cancelled in this process was taken as settled while the app was closed",
        )
    }

    @Test
    fun `an own failure kept in the cache is dropped once its row shows paid`() = test {
        whenever(sparkService.isConnected).thenReturn(true)
        whenever(sparkService.getInfo()).thenReturn(info(0uL).copy(lastSyncedAt = now.epochSeconds.toULong()))
        val store = CacheStore(InMemoryDataStore(AppCacheData(sparkUnsavedOwnFailures = setOf("a"))), clock)
        val own = sentPayment(fees = 3).copy(id = "a", status = PaymentStatus.FAILED)
        whenever(sparkService.listPayments()).thenReturn(listOf(own))
        whenever { activityRepo.getActivity(eq("hash"), any()) }
            .thenReturn(Result.success(Activity.Lightning(storedSend(PaymentState.SUCCEEDED))))
        val sut = createSut(store)
        sut.start(0).getOrThrow()
        advanceUntilIdle()

        sparkEvents.emit(SdkEvent.Synced)
        advanceUntilIdle()

        assertEquals(emptySet(), store.data.first().sparkUnsavedOwnFailures)
    }

    @Test
    fun `a send whose first sync lands during the invoice check is not refused`() = test {
        val restored = AppCacheData(sparkHistoryUnseededSince = now.epochSeconds, sparkRestoredAt = now.epochSeconds)
        val store = CacheStore(InMemoryDataStore(restored), clock)
        whenever(sparkService.isConnected).thenReturn(true)
        whenever { sparkService.getInfo() }.thenReturn(info(10_000uL).copy(lastSyncedAt = null))
        val prepared = prepared(feeSats = 0uL, createdAt = (now.epochSeconds - 600).toULong(), expirySecs = 3_600uL)
        whenever { sparkService.prepareSend(any(), anyOrNull(), anyOrNull()) }.thenReturn(prepared)
        whenever { sparkService.send(any(), anyOrNull()) }.thenReturn(sentPayment(fees = 0))
        val sut = createSut(store)
        sut.start(0).getOrThrow()
        assertFalse(sut.canListPayments())
        // Spark's first sync lands while the operators are asked about the pre-restore invoice.
        whenever { sparkService.lightningSendStatus(any()) }.doSuspendableAnswer {
            whenever { sparkService.getInfo() }
                .thenReturn(info(10_000uL).copy(lastSyncedAt = now.epochSeconds.toULong()))
            sparkEvents.emit(SdkEvent.Synced)
            repeat(100) { if (!sut.canListPayments()) delay(10) }
            assertTrue(sut.canListPayments(), "the first sync never landed")
            null
        }

        val result = sut.payInvoice("lnbc1280n1send", 128uL)

        assertTrue(result.isSuccess, "refused with '${result.exceptionOrNull()}'")
        verify(sparkService).send(any(), anyOrNull())
    }

    @Test
    fun `a spark send that returns failed is refused when keeping its unsaved failure fails too`() = test {
        whenever(sparkService.isSupported).thenReturn(true)
        whenever(sparkService.isConnected).thenReturn(true)
        whenever(sparkService.getInfo()).thenReturn(info(10_000uL).copy(lastSyncedAt = now.epochSeconds.toULong()))
        val prepared = unexpiredPrepared()
        whenever(sparkService.prepareSend(any(), anyOrNull(), anyOrNull())).thenReturn(prepared)
        whenever(sparkService.send(any(), anyOrNull())).doSuspendableAnswer {
            sentPayment(fees = 3).copy(id = it.getArgument(1), status = PaymentStatus.FAILED)
        }
        whenever { activityRepo.upsertActivity(any()) }.thenReturn(Result.failure(SdkException.Generic("storage")))
        // The cache can't keep the failure whose row didn't save either.
        val sut = createSut(ownFailureWriteFailingStore(AppCacheData()))
        val events = mutableListOf<Event>()
        backgroundScope.launch { sut.nodeEvents.collect { events += it } }
        sut.start(0).getOrThrow()

        val result = sut.payInvoice("lnbc1", 100uL)
        advanceUntilIdle()

        assertIs<SparkError.SendRefused>(result.exceptionOrNull())
        assertTrue(events.none { it is Event.PaymentFailed })
    }

    @Test
    fun `a sync whose own failure cleanup fails still ends a paid hold`() = test {
        val sentAt = now.epochSeconds
        // A superseded own failure whose cache entry can't be dropped, next to a held send Spark has since paid.
        val store = ownFailureWriteFailingStore(
            AppCacheData(
                sparkSendHashes = listOf("hash"),
                sparkSendExpiries = mapOf("hash" to sentAt + 3_600),
                sparkUncertainSends = mapOf("hash" to sentAt),
                sparkSendAttemptIds = mapOf("hash" to "attempt"),
                sparkUnsavedOwnFailures = setOf("earlier"),
            )
        )
        whenever(sparkService.isConnected).thenReturn(true)
        whenever(sparkService.getInfo()).thenReturn(info(0uL).copy(lastSyncedAt = now.epochSeconds.toULong()))
        whenever(sparkService.listPayments()).thenReturn(
            listOf(
                sentPayment(fees = 3).copy(id = "earlier", status = PaymentStatus.FAILED, timestamp = 1uL),
                sentPayment(fees = 3).copy(id = "attempt", timestamp = 2uL),
            )
        )
        val sut = createSut(store)
        sut.start(0).getOrThrow()

        sparkEvents.emit(SdkEvent.Synced)
        advanceUntilIdle()

        assertEquals(emptyMap(), store.data.first().sparkUncertainSends)
    }

    @Test
    fun `a pre-restore retry is sent when spark's first sync lands during its listing and the operators show failed`() =
        test {
            val restored = AppCacheData(sparkRestoredAt = now.epochSeconds)
            val isSyncPending = AtomicBoolean(false)
            lateinit var sut: SparkRepo
            val backing = InMemoryDataStore(restored)
            // Spark's first sync lands on the listing's first cache read, after the send's checks began.
            val store = CacheStore(
                object : DataStore<AppCacheData> by backing {
                    override val data = backing.data.onStart {
                        if (isSyncPending.compareAndSet(true, false)) {
                            whenever { sparkService.getInfo() }
                                .thenReturn(info(10_000uL).copy(lastSyncedAt = now.epochSeconds.toULong()))
                            sparkEvents.emit(SdkEvent.Synced)
                            repeat(100) { if (!sut.canListPayments()) delay(10) }
                            assertTrue(sut.canListPayments(), "the first sync never landed")
                        }
                    }
                },
                clock,
            )
            whenever(sparkService.isConnected).thenReturn(true)
            whenever { sparkService.getInfo() }.thenReturn(info(10_000uL).copy(lastSyncedAt = null))
            val earlier = sentPayment(fees = 0).copy(id = "earlier", status = PaymentStatus.FAILED)
            whenever { sparkService.listPayments() }.thenReturn(listOf(earlier))
            whenever { sparkService.lightningSendStatus(any()) }.thenReturn(PaymentStatus.FAILED)
            val prepared = prepared(feeSats = 0uL, createdAt = (now.epochSeconds - 600).toULong(), expirySecs = 3_600uL)
            whenever { sparkService.prepareSend(any(), anyOrNull(), anyOrNull()) }.doSuspendableAnswer {
                isSyncPending.set(true)
                prepared
            }
            whenever { sparkService.send(any(), anyOrNull()) }.thenReturn(sentPayment(fees = 0))
            sut = createSut(store)
            sut.start(0).getOrThrow()
            assertFalse(sut.canListPayments())

            val result = sut.payInvoice("lnbc1280n1send", 128uL)

            assertTrue(result.isSuccess, "refused with '${result.exceptionOrNull()}'")
            verify(sparkService).send(any(), anyOrNull())
        }

    /** A cache whose writes of Spark's unsaved own failures fail, as on a full disk. */
    private fun ownFailureWriteFailingStore(initial: AppCacheData): CacheStore {
        val backing = InMemoryDataStore(initial)
        return CacheStore(
            object : DataStore<AppCacheData> {
                override val data = backing.data

                override suspend fun updateData(transform: suspend (t: AppCacheData) -> AppCacheData): AppCacheData =
                    backing.updateData { current ->
                        transform(current).also {
                            if (it.sparkUnsavedOwnFailures != current.sparkUnsavedOwnFailures) {
                                throw IOException("disk full")
                            }
                        }
                    }
            },
            clock,
        )
    }

    private fun leafSelectionFailure() =
        SdkException.SparkException("Tree service error: generic error: Failed to select leaves after all retries")

    /** The idempotency key of the latest Spark send, which Spark keeps as that attempt's payment id. */
    private suspend fun sentKey(): String =
        argumentCaptor<String>().apply { verify(sparkService, atLeastOnce()).send(any(), capture()) }.lastValue

    private fun sentPayment(fees: Int) = Payment(
        id = "send",
        paymentType = PaymentType.SEND,
        status = PaymentStatus.COMPLETED,
        amount = BigInteger.valueOf(128),
        fees = BigInteger.valueOf(fees.toLong()),
        timestamp = 1uL,
        method = PaymentMethod.LIGHTNING,
        details = PaymentDetails.Lightning(
            description = null,
            invoice = "lnbc1280n1send",
            destinationPubkey = "pubkey",
            htlcDetails = SparkHtlcDetails("hash", "preimage", 1uL, SparkHtlcStatus.PREIMAGE_SHARED),
            lnurlPayInfo = null,
            lnurlWithdrawInfo = null,
            lnurlReceiveMetadata = null,
            conversionInfo = null,
        ),
        conversionDetails = null,
    )
}
