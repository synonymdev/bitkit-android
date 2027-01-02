package to.bitkit.repositories

import breez_sdk_spark.ConversionStatus
import breez_sdk_spark.CrossChainAddressDetails
import breez_sdk_spark.CrossChainAddressFamily
import breez_sdk_spark.FeePolicy
import breez_sdk_spark.GetInfoResponse
import breez_sdk_spark.InputType
import breez_sdk_spark.Payment
import breez_sdk_spark.PaymentStatus
import breez_sdk_spark.SdkEvent
import breez_sdk_spark.SdkException
import com.synonym.bitkitcore.Activity
import com.synonym.bitkitcore.PaymentState
import com.synonym.bitkitcore.UsdtDestination
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.atLeastOnce
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import to.bitkit.data.AppCacheData
import to.bitkit.data.CacheStore
import to.bitkit.data.SettingsData
import to.bitkit.data.SettingsStore
import to.bitkit.data.SparkPayoutChain
import to.bitkit.data.WalletConnectionRecovery
import to.bitkit.env.Env
import to.bitkit.models.PaykitUsdt
import to.bitkit.services.CoreService
import to.bitkit.services.NodeServiceFgState
import to.bitkit.services.SparkError
import to.bitkit.services.SparkEvent
import to.bitkit.services.SparkService
import to.bitkit.test.BaseUnitTest
import to.bitkit.test.UsdtSpendingFixtures
import to.bitkit.test.UsdtSpendingFixtures.PAYMENT_ID
import to.bitkit.test.UsdtSpendingFixtures.QUOTE_ID
import to.bitkit.test.UsdtSpendingFixtures.RECIPIENT
import to.bitkit.test.connectionRecoveryFixture
import java.io.IOException
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant

@OptIn(ExperimentalCoroutinesApi::class)
class SparkRepoUsdtSpendingTest : BaseUnitTest() {
    private val sparkService = mock<SparkService>()
    private val activityRepo = mock<ActivityRepo>()
    private val sparkEvents = MutableSharedFlow<SparkEvent>()
    private val cacheData = MutableStateFlow(AppCacheData())
    private val cacheStore = mock<CacheStore> { on { data } doReturn cacheData }
    private val settingsStore = mock<SettingsStore> { on { data } doReturn flowOf(SettingsData()) }
    private var now = Instant.fromEpochSeconds(1_800_000_000)
    private val clock = object : Clock {
        override fun now() = this@SparkRepoUsdtSpendingTest.now
    }
    private val quote = UsdtSpendingFixtures.prepared()
        .toUsdtSpendingQuote(RECIPIENT, UsdtDestination.ARBITRUM, 1_000_000uL, isMaximum = false)

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun createSut(
        connectionRecovery: WalletConnectionRecovery = connectionRecoveryFixture(settingsStore),
    ) = SparkRepo(
        bgDispatcher = testDispatcher,
        sparkService = sparkService,
        activityRepo = { activityRepo },
        cacheStore = cacheStore,
        pendingPaymentRepo = PendingPaymentRepo(),
        clock = clock,
        coreService = { mock<CoreService>() },
        settingsStore = settingsStore,
        contactResolver = { mock() },
        payoutChain = mock<SparkPayoutChain>(),
        watchGuards = mock(),
        nodeServiceFgState = NodeServiceFgState(),
        connectionRecovery = connectionRecovery,
    )

    @Before
    fun setUp() {
        Env.initAppStoragePath(tempFolder.root.absolutePath)
        whenever { sparkService.getInfo() }.thenReturn(info())
        whenever { sparkService.listUnclaimedDeposits() }.thenReturn(emptyList())
        whenever { sparkService.listPayments() }.thenReturn(emptyList())
        whenever(sparkService.events).thenReturn(sparkEvents)
        whenever { sparkService.connect(any(), any()) }.thenReturn(true)
        whenever(sparkService.isSupported).thenReturn(true)
        whenever(sparkService.isCrossChainEnabled).thenReturn(true)
        whenever { activityRepo.getActivity(any(), any()) }.thenReturn(Result.success(null))
        whenever { activityRepo.upsertActivity(any()) }.thenReturn(Result.success(Unit))
        whenever { cacheStore.update(any()) }.thenAnswer {
            val transform = it.getArgument<(AppCacheData) -> AppCacheData>(0)
            cacheData.update(transform)
        }
    }

    @Test
    fun `a send journals its quote before it sends, records the payment and closes the journal`() = test {
        var journalAtSend: PendingUsdtSpendingSend? = null
        whenever { sparkService.send(any(), anyOrNull()) }.doSuspendableAnswer {
            journalAtSend = cacheData.value.pendingUsdtSpendingSend
            UsdtSpendingFixtures.payment(id = requireNotNull(journalAtSend?.transferId))
        }
        val sut = createSut()

        val result = sut.sendUsdt(quote).getOrThrow()

        assertEquals(QUOTE_ID, journalAtSend?.quoteId)
        assertEquals(1_503uL, journalAtSend?.debitSats)
        assertEquals(journalAtSend?.transferId, result.id)
        // The journal closes once the screen shows the outcome.
        assertNotNull(cacheData.value.pendingUsdtSpendingSend)
        whenever { sparkService.getPayment(result.id) }.thenReturn(UsdtSpendingFixtures.payment(id = result.id))
        sut.finishUsdtSend(result.id, quote.recipient)
        assertNull(cacheData.value.pendingUsdtSpendingSend)
        assertEquals("pubkey", result.transfer?.sourcePubkey)
        val saved = argumentCaptor<Activity>()
            .apply { verify(activityRepo, atLeastOnce()).upsertActivity(capture()) }
            .firstValue
        assertEquals(result.id, (saved as Activity.Lightning).v1.id)
        // The deposit's Spark id is the journal's, so Spark lists it under that id also without Orchestra's details.
        verify(sparkService).send(eq(quote.prepared), eq(journalAtSend?.transferId))
        assertNotNull(journalAtSend?.transferId)
    }

    @Test
    fun `a deposit spark lists without orchestra's details holds the next payment to its recipient once`() = test {
        whenever { sparkService.send(any(), anyOrNull()) }.thenAnswer { throw IOException("killed") }
        val sut = createSut()
        assertIs<UsdtSpendingError.Pending>(sut.sendUsdt(quote).exceptionOrNull())
        val transferId = requireNotNull(cacheData.value.pendingUsdtSpendingSend?.transferId)

        // Past the grace and synced, the untagged deposit still counts as sent.
        now += 11.minutes
        whenever { sparkService.getInfo() }.thenReturn(info().copy(lastSyncedAt = now.epochSeconds.toULong()))
        whenever { sparkService.listPayments() }.thenReturn(
            listOf(UsdtSpendingFixtures.payment(info = null, id = transferId, status = PaymentStatus.COMPLETED))
        )

        assertTrue(sut.hasOpenUsdtSend(quote.recipient))
        assertNull(cacheData.value.pendingUsdtSpendingSend)
        assertFalse(sut.hasOpenUsdtSend(quote.recipient))
        // Its row comes from the journal, since Spark has no Orchestra details for it.
        val saved = argumentCaptor<Activity>().apply { verify(activityRepo).upsertActivity(capture()) }.firstValue
        assertEquals(transferId, (saved as Activity.Lightning).v1.id)
        assertEquals("ethereum:${PaykitUsdt.TOKEN}@42161/transfer?address=$RECIPIENT", saved.v1.invoice)
        assertEquals(PaymentState.PENDING, saved.v1.status)
    }

    @Test
    fun `a deposit listed untagged leaves a row orchestra already settled as it is`() = test {
        whenever { sparkService.send(any(), anyOrNull()) }.thenAnswer { throw IOException("killed") }
        val sut = createSut()
        assertIs<UsdtSpendingError.Pending>(sut.sendUsdt(quote).exceptionOrNull())
        val transferId = requireNotNull(cacheData.value.pendingUsdtSpendingSend?.transferId)
        val delivered = UsdtSpendingFixtures.orchestra(ConversionStatus.COMPLETED).toCrossChainTransfer(null)
        val settled = usdtSpendingActivity(
            UsdtSpendingFixtures.payment(id = transferId, status = PaymentStatus.COMPLETED),
            delivered,
            existing = null,
        )
        whenever { activityRepo.getActivity(any(), any()) }.thenReturn(Result.success(Activity.Lightning(settled)))

        whenever { sparkService.listPayments() }.thenReturn(
            listOf(UsdtSpendingFixtures.payment(info = null, id = transferId, status = PaymentStatus.COMPLETED))
        )

        assertFalse(sut.hasOpenUsdtSend("0xsomeoneelse"))
        assertNull(cacheData.value.pendingUsdtSpendingSend)
        verify(activityRepo, never()).upsertActivity(any())
    }

    @Test
    fun `an older pending delivery leaves a settled row as it is`() = test {
        val delivered = UsdtSpendingFixtures.orchestra(ConversionStatus.COMPLETED).toCrossChainTransfer(null)
        val settled = usdtSpendingActivity(
            UsdtSpendingFixtures.payment(status = PaymentStatus.COMPLETED),
            delivered,
            existing = null,
        )
        whenever { activityRepo.getActivity(any(), any()) }.thenReturn(Result.success(Activity.Lightning(settled)))
        whenever { sparkService.getPayment(any()) }
            .thenReturn(UsdtSpendingFixtures.payment(status = PaymentStatus.COMPLETED))
        val sut = createSut()

        assertTrue(sut.usdtSpendingPayment(PAYMENT_ID).isSuccess)

        verify(activityRepo, never()).upsertActivity(any())
    }

    @Test
    fun `a deposit listed untagged while still pending keeps its journal until its row is final`() = test {
        whenever { sparkService.send(any(), anyOrNull()) }.thenAnswer { throw IOException("killed") }
        val sut = createSut()
        assertIs<UsdtSpendingError.Pending>(sut.sendUsdt(quote).exceptionOrNull())
        val transferId = requireNotNull(cacheData.value.pendingUsdtSpendingSend?.transferId)

        whenever { sparkService.listPayments() }
            .thenReturn(listOf(UsdtSpendingFixtures.payment(info = null, id = transferId)))
        assertTrue(sut.hasOpenUsdtSend("0xsomeoneelse"))
        assertEquals(transferId, cacheData.value.pendingUsdtSpendingSend?.transferId)

        whenever { sparkService.listPayments() }.thenReturn(
            listOf(UsdtSpendingFixtures.payment(info = null, id = transferId, status = PaymentStatus.COMPLETED))
        )
        assertFalse(sut.hasOpenUsdtSend("0xsomeoneelse"))
        assertNull(cacheData.value.pendingUsdtSpendingSend)
        val saved = argumentCaptor<Activity>().apply { verify(activityRepo, times(2)).upsertActivity(capture()) }
        // Its delivery is unknown without Orchestra's details, so the closed journal leaves the row pending.
        assertEquals(PaymentState.PENDING, (saved.lastValue as Activity.Lightning).v1.status)
    }

    @Test
    fun `a send the user saw go out holds no payment once its row is final`() = test {
        var transferId = ""
        whenever { sparkService.send(any(), anyOrNull()) }.doSuspendableAnswer {
            transferId = requireNotNull(cacheData.value.pendingUsdtSpendingSend?.transferId)
            UsdtSpendingFixtures.payment(info = null, id = transferId)
        }
        val sut = createSut()
        sut.sendUsdt(quote).getOrThrow()
        assertEquals(false, cacheData.value.pendingUsdtSpendingSend?.isOutcomeSeen)
        whenever { sparkService.getPayment(transferId) }
            .thenReturn(UsdtSpendingFixtures.payment(info = null, id = transferId))
        sut.finishUsdtSend(transferId, quote.recipient)
        assertEquals(true, cacheData.value.pendingUsdtSpendingSend?.isOutcomeSeen)

        whenever { sparkService.listPayments() }.thenReturn(
            listOf(UsdtSpendingFixtures.payment(info = null, id = transferId, status = PaymentStatus.COMPLETED))
        )

        assertFalse(sut.hasOpenUsdtSend(quote.recipient))
        assertNull(cacheData.value.pendingUsdtSpendingSend)
    }

    @Test
    fun `a row from the journal that fails to save keeps the journal and saves on the next settle`() = test {
        whenever { sparkService.send(any(), anyOrNull()) }.thenAnswer { throw IOException("killed") }
        val sut = createSut()
        assertIs<UsdtSpendingError.Pending>(sut.sendUsdt(quote).exceptionOrNull())
        val transferId = requireNotNull(cacheData.value.pendingUsdtSpendingSend?.transferId)
        whenever { sparkService.listPayments() }.thenReturn(
            listOf(UsdtSpendingFixtures.payment(info = null, id = transferId, status = PaymentStatus.COMPLETED))
        )
        whenever { activityRepo.upsertActivity(any()) }.thenReturn(Result.failure(IOException("disk")))

        assertTrue(sut.hasOpenUsdtSend("0xsomeoneelse"))
        assertEquals(transferId, cacheData.value.pendingUsdtSpendingSend?.transferId)

        whenever { activityRepo.upsertActivity(any()) }.thenReturn(Result.success(Unit))
        assertFalse(sut.hasOpenUsdtSend("0xsomeoneelse"))
        assertNull(cacheData.value.pendingUsdtSpendingSend)
    }

    @Test
    fun `a quote spark refuses as expired closes its journal`() = test {
        whenever { sparkService.send(any(), anyOrNull()) }.thenAnswer {
            now = Instant.fromEpochSeconds(quote.expiresAt!!.toLong())
            throw SdkException.InvalidInput("Cross-chain quote has expired. Please re-prepare.")
        }

        val result = createSut().sendUsdt(quote)

        assertIs<UsdtSpendingError.QuoteExpired>(result.exceptionOrNull())
        assertNull(cacheData.value.pendingUsdtSpendingSend)
    }

    @Test
    fun `invalid input before the quote expired keeps its journal`() = test {
        whenever { sparkService.send(any(), anyOrNull()) }.thenAnswer { throw SdkException.InvalidInput("bad") }

        val result = createSut().sendUsdt(quote)

        assertIs<UsdtSpendingError.Pending>(result.exceptionOrNull())
        assertEquals(QUOTE_ID, cacheData.value.pendingUsdtSpendingSend?.quoteId)
    }

    @Test
    fun `a cancelled caller does not cancel a send that started`() = test {
        val sending = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Payment>()
        whenever { sparkService.send(any(), anyOrNull()) }.doSuspendableAnswer {
            sending.complete(Unit)
            release.await()
        }
        val sut = createSut()

        val job = launch { sut.sendUsdt(quote) }
        sending.await()
        job.cancel()
        release.complete(UsdtSpendingFixtures.payment())
        job.join()

        val saved = argumentCaptor<Activity>().apply { verify(activityRepo).upsertActivity(capture()) }.firstValue
        assertEquals(PAYMENT_ID, (saved as Activity.Lightning).v1.id)
        // No screen showed the outcome, so the journal stays and its settle holds the recipient.
        assertEquals(false, cacheData.value.pendingUsdtSpendingSend?.isOutcomeSeen)
    }

    @Test
    fun `a send that hangs as its wallet is wiped holds up none of the next wallet's`() = test {
        val release = CompletableDeferred<Payment>()
        whenever { sparkService.send(any(), anyOrNull()) }.doSuspendableAnswer { release.await() }
        val sut = createSut()
        val hanging = launch { sut.sendUsdt(quote) }
        runCurrent()
        assertIs<UsdtSpendingError.Pending>(sut.heldUsdtSend(RECIPIENT))

        sut.wipe(0)
        cacheData.value = AppCacheData()

        assertNull(sut.heldUsdtSend(RECIPIENT))
        release.complete(UsdtSpendingFixtures.payment())
        hanging.join()
    }

    @Test
    fun `a quote of a wiped wallet is paid by no next wallet`() = test {
        whenever { sparkService.prepareCrossChain(any(), any(), any(), anyOrNull()) }
            .thenReturn(UsdtSpendingFixtures.prepared())
        val connectionRecovery = connectionRecoveryFixture(settingsStore)
        val sut = createSut(connectionRecovery)
        val reviewed = sut
            .quoteUsdt(RECIPIENT, UsdtDestination.ARBITRUM, UsdtSpendingFixtures.route(), 1_000_000uL, 10_000uL)
            .getOrThrow()
        connectionRecovery.withIdentityChange { sut.wipe(0).getOrThrow() }

        assertIs<SparkError.SendRefused>(sut.sendUsdt(reviewed).exceptionOrNull())

        assertNull(cacheData.value.pendingUsdtSpendingSend)
        verify(sparkService, never()).send(any(), anyOrNull())
    }

    @Test
    fun `a quote that takes more sats than asked is refused`() = test {
        whenever { sparkService.prepareCrossChain(any(), any(), any(), anyOrNull()) }
            .thenReturn(UsdtSpendingFixtures.prepared(amountIn = 3_000))

        val result = createSut()
            .quoteUsdt(RECIPIENT, UsdtDestination.ARBITRUM, UsdtSpendingFixtures.route(), 1_000_000uL, 1_500uL)

        assertIs<UsdtSpendingError.RouteUnavailable>(result.exceptionOrNull())
    }

    @Test
    fun `a send whose call failed continues as submitted when spark lists it`() = test {
        whenever { sparkService.send(any(), anyOrNull()) }.thenAnswer { throw IOException("connection reset") }
        // Spark lists the deposit under the journal's transfer id.
        var transferId: String? = null
        whenever { sparkService.listPayments() }.thenAnswer {
            transferId = cacheData.value.pendingUsdtSpendingSend?.transferId ?: transferId
            listOfNotNull(transferId?.let { UsdtSpendingFixtures.payment(id = it) })
        }

        val result = createSut().sendUsdt(quote)

        assertEquals(transferId, result.getOrThrow().id)
        assertNotNull(cacheData.value.pendingUsdtSpendingSend)
        verify(sparkService, times(1)).send(any(), anyOrNull())
    }

    @Test
    fun `an unknown outcome that went out holds the next payment to its recipient once`() = test {
        whenever { sparkService.send(any(), anyOrNull()) }.thenAnswer { throw IOException("timeout") }
        whenever { sparkService.listPayments() }.thenReturn(emptyList())
        val sut = createSut()
        assertIs<UsdtSpendingError.Pending>(sut.sendUsdt(quote).exceptionOrNull())

        val transferId = requireNotNull(cacheData.value.pendingUsdtSpendingSend?.transferId)
        whenever { sparkService.listPayments() }.thenReturn(listOf(UsdtSpendingFixtures.payment(id = transferId)))

        assertFalse(sut.hasOpenUsdtSend("0xsomeoneelse"))
        // Refused once, saying the earlier send went out.
        assertIs<UsdtSpendingError.SentEarlier>(sut.sendUsdt(quote).exceptionOrNull())
        assertNull(cacheData.value.pendingUsdtSpendingSend)
        verify(sparkService, times(1)).send(any(), anyOrNull())

        whenever { sparkService.send(any(), anyOrNull()) }.thenReturn(UsdtSpendingFixtures.payment())
        assertEquals(PAYMENT_ID, sut.sendUsdt(quote).getOrThrow().id)
        verify(sparkService, times(2)).send(any(), anyOrNull())
    }

    @Test
    fun `a held recipient stays held once across a relaunch`() = test {
        whenever { sparkService.send(any(), anyOrNull()) }.thenAnswer { throw IOException("timeout") }
        assertIs<UsdtSpendingError.Pending>(createSut().sendUsdt(quote).exceptionOrNull())
        val transferId = requireNotNull(cacheData.value.pendingUsdtSpendingSend?.transferId)
        whenever { sparkService.listPayments() }.thenReturn(listOf(UsdtSpendingFixtures.payment(id = transferId)))

        // The settle closes the journal and holds the recipient in the same write, so it survives the process.
        assertFalse(createSut().hasOpenUsdtSend("0xsomeoneelse"))
        assertNull(cacheData.value.pendingUsdtSpendingSend)

        val relaunched = createSut()
        assertTrue(relaunched.hasOpenUsdtSend(RECIPIENT.uppercase()))
        assertFalse(relaunched.hasOpenUsdtSend(RECIPIENT))
    }

    @Test
    fun `a journal that fails to close keeps holding payments until the next settle closes it`() = test {
        whenever { sparkService.send(any(), anyOrNull()) }.thenAnswer { throw IOException("timeout") }
        val sut = createSut()
        assertIs<UsdtSpendingError.Pending>(sut.sendUsdt(quote).exceptionOrNull())
        val transferId = requireNotNull(cacheData.value.pendingUsdtSpendingSend?.transferId)
        whenever { sparkService.listPayments() }.thenReturn(listOf(UsdtSpendingFixtures.payment(id = transferId)))
        whenever { cacheStore.update(any()) }.thenAnswer { throw IOException("disk full") }

        assertTrue(sut.hasOpenUsdtSend("0xsomeoneelse"))
        assertNotNull(cacheData.value.pendingUsdtSpendingSend)

        whenever { cacheStore.update(any()) }.thenAnswer {
            cacheData.update(it.getArgument<(AppCacheData) -> AppCacheData>(0))
        }
        assertFalse(sut.hasOpenUsdtSend("0xsomeoneelse"))
        assertTrue(sut.hasOpenUsdtSend(RECIPIENT))
    }

    @Test
    fun `a send whose outcome no screen showed holds the next payment to its recipient once`() = test {
        whenever { sparkService.send(any(), anyOrNull()) }.doSuspendableAnswer {
            UsdtSpendingFixtures.payment(id = requireNotNull(cacheData.value.pendingUsdtSpendingSend?.transferId))
        }
        val transferId = createSut().sendUsdt(quote).getOrThrow().id
        whenever { sparkService.listPayments() }.thenReturn(listOf(UsdtSpendingFixtures.payment(id = transferId)))

        // A relaunch before the screen showed it: the settle holds the recipient once.
        val relaunched = createSut()
        assertTrue(relaunched.hasOpenUsdtSend(RECIPIENT))
        assertFalse(relaunched.hasOpenUsdtSend(RECIPIENT))
    }

    @Test
    fun `showing the outcome after an early settle releases its hold`() = test {
        whenever { sparkService.send(any(), anyOrNull()) }.doSuspendableAnswer {
            UsdtSpendingFixtures.payment(id = requireNotNull(cacheData.value.pendingUsdtSpendingSend?.transferId))
        }
        val sut = createSut()
        val transferId = sut.sendUsdt(quote).getOrThrow().id
        whenever { sparkService.listPayments() }.thenReturn(listOf(UsdtSpendingFixtures.payment(id = transferId)))
        assertFalse(sut.hasOpenUsdtSend("0xsomeoneelse"))
        assertEquals(mapOf(RECIPIENT.lowercase() to transferId), cacheData.value.heldUsdtSends)

        sut.finishUsdtSend(transferId, quote.recipient)

        assertTrue(cacheData.value.heldUsdtSends.isEmpty())
    }

    @Test
    fun `showing an earlier send's outcome keeps the hold a later send set`() = test {
        whenever { sparkService.send(any(), anyOrNull()) }.doSuspendableAnswer {
            UsdtSpendingFixtures.payment(id = requireNotNull(cacheData.value.pendingUsdtSpendingSend?.transferId))
        }
        val sut = createSut()
        val first = sut.sendUsdt(quote).getOrThrow().id
        whenever { sparkService.listPayments() }.thenReturn(listOf(UsdtSpendingFixtures.payment(id = first)))
        assertTrue(sut.hasOpenUsdtSend(RECIPIENT))
        whenever { sparkService.send(any(), anyOrNull()) }.thenAnswer { throw IOException("timeout") }
        assertIs<UsdtSpendingError.Pending>(sut.sendUsdt(quote).exceptionOrNull())
        val second = requireNotNull(cacheData.value.pendingUsdtSpendingSend?.transferId)
        whenever { sparkService.listPayments() }.thenReturn(
            listOf(UsdtSpendingFixtures.payment(id = first), UsdtSpendingFixtures.payment(id = second))
        )
        assertFalse(sut.hasOpenUsdtSend("0xsomeoneelse"))
        assertEquals(mapOf(RECIPIENT.lowercase() to second), cacheData.value.heldUsdtSends)

        sut.finishUsdtSend(first, quote.recipient)

        assertTrue(sut.hasOpenUsdtSend(RECIPIENT))
    }

    @Test
    fun `an unknown outcome that turned out failed holds no payment`() = test {
        whenever { sparkService.send(any(), anyOrNull()) }.thenAnswer { throw IOException("timeout") }
        whenever { sparkService.listPayments() }.thenReturn(emptyList())
        val sut = createSut()
        assertIs<UsdtSpendingError.Pending>(sut.sendUsdt(quote).exceptionOrNull())

        val transferId = requireNotNull(cacheData.value.pendingUsdtSpendingSend?.transferId)
        whenever { sparkService.listPayments() }
            .thenReturn(listOf(UsdtSpendingFixtures.payment(status = PaymentStatus.FAILED, id = transferId)))

        assertFalse(sut.hasOpenUsdtSend(quote.recipient))
        assertNull(cacheData.value.pendingUsdtSpendingSend)
    }

    @Test
    fun `a send spark refused before sending fails and closes its journal`() = test {
        whenever { sparkService.send(any(), anyOrNull()) }.thenAnswer { throw SdkException.InsufficientFunds(null) }

        val result = createSut().sendUsdt(quote)

        assertIs<UsdtSpendingError.InsufficientFunds>(result.exceptionOrNull())
        assertNull(cacheData.value.pendingUsdtSpendingSend)
        // A refused send never looks for an earlier payment to the same recipient.
        verify(sparkService, never()).listPayments()
    }

    @Test
    fun `a send whose outcome is unknown keeps its journal and refuses the next send`() = test {
        whenever { sparkService.send(any(), anyOrNull()) }.thenAnswer { throw IOException("timeout") }
        val sut = createSut()

        val unknown = sut.sendUsdt(quote).exceptionOrNull()
        assertIs<UsdtSpendingError.Pending>(unknown)
        assertIs<IOException>(unknown.cause)
        assertEquals(QUOTE_ID, cacheData.value.pendingUsdtSpendingSend?.quoteId)
        assertTrue(sut.hasOpenUsdtSend(quote.recipient))
        assertIs<UsdtSpendingError.Pending>(sut.sendUsdt(quote).exceptionOrNull())
        verify(sparkService, times(1)).send(any(), anyOrNull())

        // Past its grace the journal stays while Spark's list can't be read or Spark hasn't synced since the send.
        now += 11.minutes
        whenever { sparkService.send(any(), anyOrNull()) }.thenReturn(UsdtSpendingFixtures.payment())
        var isListReadable = false
        whenever { sparkService.listPayments() }.thenAnswer {
            if (!isListReadable) throw IOException("offline")
            emptyList<Payment>()
        }
        assertIs<UsdtSpendingError.Pending>(sut.sendUsdt(quote).exceptionOrNull())
        isListReadable = true
        assertIs<UsdtSpendingError.Pending>(sut.sendUsdt(quote).exceptionOrNull())

        // A sync from within the grace, when the send call may still have been running, doesn't count.
        whenever { sparkService.getInfo() }
            .thenReturn(info().copy(lastSyncedAt = (now - 10.minutes).epochSeconds.toULong()))
        assertIs<UsdtSpendingError.Pending>(sut.sendUsdt(quote).exceptionOrNull())

        // Synced after the grace and still unlisted, it never went out, so the journal drops.
        whenever { sparkService.getInfo() }.thenReturn(info().copy(lastSyncedAt = now.epochSeconds.toULong()))
        assertEquals(PAYMENT_ID, sut.sendUsdt(quote).getOrThrow().id)
    }

    @Test
    fun `a second send while one is sending sends nothing`() = test {
        val release = CompletableDeferred<Unit>()
        whenever { sparkService.send(any(), anyOrNull()) }.doSuspendableAnswer {
            release.await()
            UsdtSpendingFixtures.payment()
        }
        val sut = createSut()

        val first = async { sut.sendUsdt(quote) }
        val second = sut.sendUsdt(quote)
        release.complete(Unit)

        assertIs<UsdtSpendingError.Pending>(second.exceptionOrNull())
        assertEquals(PAYMENT_ID, first.await().getOrThrow().id)
        verify(sparkService, times(1)).send(any(), anyOrNull())
    }

    @Test
    fun `an expired quote is not sent`() = test {
        now = Instant.fromEpochSeconds(quote.expiresAt!!.toLong())

        assertIs<UsdtSpendingError.QuoteExpired>(createSut().sendUsdt(quote).exceptionOrNull())
        verify(sparkService, never()).send(any(), anyOrNull())
    }

    @Test
    fun `orchestra's later delivery lands on the activity and reaches the review`() = test {
        whenever(sparkService.isConnected).thenReturn(true)
        val sut = createSut()
        sut.start(0).getOrThrow()
        val update = async { sut.usdtSpendingPayments.first() }
        val delivered = UsdtSpendingFixtures.payment(
            UsdtSpendingFixtures.orchestra(ConversionStatus.COMPLETED, deliveredAmount = 979_500, txHash = "0xdead"),
            status = PaymentStatus.COMPLETED,
        )

        sparkEvents.emit(SparkEvent(SdkEvent.PaymentMetadataUpdated(delivered), walletGeneration = 0L))

        val transfer = update.await().transfer
        assertEquals("979500", transfer?.deliveredAmount)
        assertEquals("0xdead", transfer?.txHash)
        verify(activityRepo).upsertActivity(any())
    }

    @Test
    fun `the route comes from spark's parse of the address and matches the network`() = test {
        val details = CrossChainAddressDetails(RECIPIENT, CrossChainAddressFamily.EVM, null, null, null)
        val route = UsdtSpendingFixtures.route()
        whenever { sparkService.parse(RECIPIENT) }.thenReturn(InputType.CrossChainAddress(details))
        whenever { sparkService.crossChainRoutes(details) }.thenReturn(listOf(route))
        val sut = createSut()

        assertSame(route, sut.usdtRoute(RECIPIENT, UsdtDestination.ARBITRUM).getOrThrow())
        assertNull(sut.usdtRoute(RECIPIENT, UsdtDestination.POLYGON).getOrThrow())
        whenever(sparkService.isCrossChainEnabled).thenReturn(false)
        assertNull(sut.usdtRoute(RECIPIENT, UsdtDestination.ARBITRUM).getOrThrow())
    }

    @Test
    fun `a typed quote spends its amount with the fees included`() = test {
        whenever { sparkService.prepareCrossChain(any(), any(), any(), anyOrNull()) }
            .thenReturn(UsdtSpendingFixtures.prepared(amountIn = 9_997, transferFeeSats = 3uL))
        val sut = createSut()

        val quote = sut
            .quoteUsdt(RECIPIENT, UsdtDestination.ARBITRUM, UsdtSpendingFixtures.route(), 1_000_000uL, 10_000uL)

        assertEquals(10_000uL, quote.getOrThrow().debitSats)
        verify(sparkService).prepareCrossChain(eq(RECIPIENT), any(), eq(10_000uL), eq(FeePolicy.FEES_INCLUDED))
        // Its transfer fee on top of a deposit of all the sats asked spends more than asked.
        whenever { sparkService.prepareCrossChain(any(), any(), any(), anyOrNull()) }
            .thenReturn(UsdtSpendingFixtures.prepared(amountIn = 10_000, transferFeeSats = 3uL))
        assertIs<UsdtSpendingError.RouteUnavailable>(
            sut.quoteUsdt(RECIPIENT, UsdtDestination.ARBITRUM, UsdtSpendingFixtures.route(), 1_000_000uL, 10_000uL)
                .exceptionOrNull()
        )
    }

    @Test
    fun `a quote is refused when an emergency exit starts while it is asked for`() = test {
        val sut = createSut()
        whenever(sparkService.prepareCrossChain(any(), any(), any(), anyOrNull())).thenAnswer {
            sut.holdForExit()
            UsdtSpendingFixtures.prepared(amountIn = 9_997, transferFeeSats = 3uL)
        }

        assertIs<SparkError.SendRefused>(
            sut.quoteUsdt(RECIPIENT, UsdtDestination.ARBITRUM, UsdtSpendingFixtures.route(), 1_000_000uL, 10_000uL)
                .exceptionOrNull()
        )
    }

    @Test
    fun `a maximum quote spends its amount with the fees included`() = test {
        whenever { sparkService.prepareCrossChain(any(), any(), any(), anyOrNull()) }
            .thenReturn(UsdtSpendingFixtures.prepared())

        createSut().quoteUsdt(RECIPIENT, UsdtDestination.ARBITRUM, UsdtSpendingFixtures.route(), 1uL, 10_000uL, true)
            .getOrThrow()

        verify(sparkService).prepareCrossChain(eq(RECIPIENT), any(), eq(10_000uL), eq(FeePolicy.FEES_INCLUDED))
    }

    private fun info() = GetInfoResponse(
        identityPubkey = "pubkey",
        balanceSats = 0uL,
        tokenBalances = emptyMap(),
        recoverableFundsSats = 0uL,
        lastSyncError = null,
        lastSyncedAt = 1uL,
    )
}
