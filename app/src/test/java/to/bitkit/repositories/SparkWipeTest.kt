package to.bitkit.repositories

import breez_sdk_spark.Bolt11InvoiceDetails
import breez_sdk_spark.BreezSdk
import breez_sdk_spark.FeePolicy
import breez_sdk_spark.GetInfoResponse
import breez_sdk_spark.ListPaymentsResponse
import breez_sdk_spark.ListUnclaimedDepositsResponse
import breez_sdk_spark.PrepareSendPaymentResponse
import breez_sdk_spark.SdkException
import breez_sdk_spark.SendPaymentMethod
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import to.bitkit.data.AppCacheData
import to.bitkit.data.CacheStore
import to.bitkit.data.ProfileRemovalStore
import to.bitkit.data.SettingsStore
import to.bitkit.data.WalletSessionEnded
import to.bitkit.data.WalletSessions
import to.bitkit.data.keychain.Keychain
import to.bitkit.env.Env
import to.bitkit.services.NodeServiceFgState
import to.bitkit.services.OpenedSparkSdk
import to.bitkit.services.SparkError
import to.bitkit.services.SparkSdkOpener
import to.bitkit.services.SparkService
import to.bitkit.test.BaseUnitTest
import to.bitkit.test.FakeWatchGuardState
import to.bitkit.test.InMemoryDataStore
import java.math.BigInteger
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/** What a wallet started, over the real [SparkService], once it was wiped and the next wallet connected. */
@OptIn(ExperimentalCoroutinesApi::class)
class SparkWipeTest : BaseUnitTest() {
    private companion object {
        const val INVOICE = "lnbc1old"
        val PAYMENT_HASH = "ab".repeat(32)
        const val LEAF_SELECTION_FAILURE =
            "Tree service error: generic error: Failed to select leaves after all retries"
    }

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val walletSessions = WalletSessions()

    private val now = Instant.fromEpochSeconds(1_800_000_000)
    private val clock = object : Clock {
        override fun now() = this@SparkWipeTest.now
    }
    private val firstWallet = mock<BreezSdk>()
    private val nextWallet = mock<BreezSdk>()
    private val keychain = mock<Keychain>()
    private val sdkOpener = mock<SparkSdkOpener>()
    private val activityRepo = mock<ActivityRepo>()
    private val cacheStore = CacheStore(InMemoryDataStore(AppCacheData()), clock)

    @Before
    fun setUp() {
        Env.initAppStoragePath(tempFolder.root.absolutePath)
        whenever(keychain.loadString(any())).thenReturn("seed")
        whenever { sdkOpener.open(any(), anyOrNull(), any(), any(), any()) }
            .thenReturn(OpenedSparkSdk(firstWallet, ByteArray(32) { 1 }))
            .thenReturn(OpenedSparkSdk(nextWallet, ByteArray(32) { 2 }))
        val prepared = prepared()
        listOf(firstWallet, nextWallet).forEach { sdk ->
            whenever { sdk.addEventListener(any()) }.thenReturn("listener")
            whenever { sdk.removeEventListener(any()) }.thenReturn(true)
            whenever { sdk.getInfo(any()) }.thenReturn(info())
            whenever { sdk.listPayments(any()) }.thenReturn(ListPaymentsResponse(emptyList()))
            whenever { sdk.listUnclaimedDeposits(any()) }.thenReturn(ListUnclaimedDepositsResponse(emptyList()))
            whenever { sdk.prepareSendPayment(any()) }.thenReturn(prepared)
        }
        whenever { activityRepo.getActivity(any(), any()) }.thenReturn(Result.success(null))
        whenever { activityRepo.upsertActivity(any()) }.thenReturn(Result.success(Unit))
    }

    @Test
    fun `an invoice whose send could not pick its coins is never paid by the wallet opened after a wipe`() = test {
        whenever { firstWallet.sendPayment(any()) }
            .doSuspendableAnswer { throw SdkException.SparkException(LEAF_SELECTION_FAILURE) }
        val sut = createSut()
        sut.start(0).getOrThrow()
        runCurrent()

        val sent = async { sut.payInvoice(INVOICE, 100uL) }
        runCurrent()
        verify(firstWallet, times(1)).sendPayment(any())

        sut.wipeAndOpenNext()
        advanceTimeBy(1.minutes)
        advanceUntilIdle()

        verify(nextWallet, never()).sendPayment(any())
        assertTrue(sent.await().isFailure)
    }

    @Test
    fun `a payment spark still sends when its wallet is wiped holds the next wallet back until it ends`() = test {
        val isReleased = CompletableDeferred<Unit>()
        whenever { firstWallet.sendPayment(any()) }.doSuspendableAnswer {
            withContext(NonCancellable) { isReleased.await() }
            throw SdkException.SparkException(LEAF_SELECTION_FAILURE)
        }
        val sut = createSut()
        sut.start(0).getOrThrow()
        val sent = async { sut.payInvoice(INVOICE, 100uL) }
        runCurrent()

        walletSessions.end()

        assertFalse(walletSessions.awaitOver(15.seconds))
        isReleased.complete(Unit)
        assertTrue(walletSessions.awaitOver(15.seconds))
        assertIs<WalletSessionEnded>(sent.await().exceptionOrNull())
        verify(firstWallet, times(1)).sendPayment(any())
    }

    @Test
    fun `a payment that ends after its wallet is wiped leaves nothing in the next wallet`() = test {
        val isReleased = CompletableDeferred<Unit>()
        whenever { firstWallet.sendPayment(any()) }.doSuspendableAnswer {
            withContext(NonCancellable) { isReleased.await() }
            throw SdkException.SparkException("network error")
        }
        val sut = createSut()
        sut.start(0).getOrThrow()
        runCurrent()
        val sent = async { sut.payInvoice(INVOICE, 100uL) }
        runCurrent()
        assertTrue(cacheStore.data.first().sparkUncertainSends.isNotEmpty())

        sut.wipeAndOpenNext()
        isReleased.complete(Unit)
        advanceTimeBy(1.minutes)
        runCurrent()

        assertTrue(sent.await().isFailure)
        assertEquals(emptyMap(), cacheStore.data.first().sparkUncertainSends)
        assertEquals(emptySet(), cacheStore.data.first().sparkSendHashes.toSet())
        verify(nextWallet, never()).sendPayment(any())
    }

    @Test
    fun `a wallet that a failed wipe left in place pays again over the same connection`() = test {
        whenever { firstWallet.sendPayment(any()) }
            .doSuspendableAnswer { throw SdkException.SparkException("network error") }
        val sut = createSut()
        sut.start(0).getOrThrow()

        walletSessions.end()
        walletSessions.open()
        sut.resumeAfterFailedWipe()
        val sent = async { sut.payInvoice(INVOICE, 100uL) }
        runCurrent()

        verify(firstWallet, never()).disconnect()
        verify(firstWallet).sendPayment(any())
        sent.cancel()
    }

    @Test
    fun `a failed wipe keeps the payment spark still has in doubt`() = test {
        whenever { firstWallet.sendPayment(any()) }
            .doSuspendableAnswer { throw SdkException.SparkException("network error") }
        val sut = createSut()
        sut.start(0).getOrThrow()
        assertIs<PaymentPendingException>(sut.payInvoice(INVOICE, 100uL).exceptionOrNull())

        walletSessions.end()
        walletSessions.open()
        sut.resumeAfterFailedWipe()

        assertTrue(cacheStore.data.first().sparkUncertainSends.isNotEmpty())
        assertTrue(sut.state.value.isReady)
    }

    @Test
    fun `nothing uses spark for a wallet whose wipe has begun`() = test {
        val service = createService()
        walletSessions.bound { service.connect(0) }
        val recovering = checkNotNull(service.exitRecovering())

        walletSessions.end()

        assertFailsWith<SparkError.NotConnected> { service.syncWallet() }
        assertFailsWith<SparkError.NotConnected> { service.sendKey(PAYMENT_HASH, 0) }
        assertNull(service.exitRecovering())
        assertFailsWith<WalletSessionEnded> { recovering.exportExitState() }
    }

    @Test
    fun `a wallet still connecting when it is wiped is closed`() = test {
        val isOpened = CompletableDeferred<Unit>()
        var isClosed = false
        whenever { sdkOpener.open(any(), anyOrNull(), any(), any(), any()) }.doSuspendableAnswer {
            withContext(NonCancellable) { isOpened.await() }
            OpenedSparkSdk(firstWallet, ByteArray(32) { 1 })
        }
        whenever { firstWallet.disconnect() }.doSuspendableAnswer {
            yield()
            isClosed = true
        }
        val sut = createSut()
        val started = async { sut.start(0) }
        runCurrent()

        walletSessions.end()
        isOpened.complete(Unit)
        advanceUntilIdle()

        assertTrue(started.await().isFailure)
        assertTrue(isClosed)
        verify(firstWallet, never()).addEventListener(any())
    }

    // Opens the next wallet without the wait for the wiped one's work, which the binding must hold without.
    private suspend fun SparkRepo.wipeAndOpenNext() {
        setWiping(true)
        walletSessions.end()
        wipe(0).getOrThrow()
        cacheStore.reset()
        setWiping(false)
        walletSessions.open()
        start(0).getOrThrow()
    }

    private fun createSut() = SparkRepo(
        bgDispatcher = testDispatcher,
        sparkService = createService(),
        activityRepo = { activityRepo },
        cacheStore = cacheStore,
        contactResolver = { mock() },
        pendingPaymentRepo = PendingPaymentRepo(),
        clock = clock,
        coreService = { mock() },
        settingsStore = mock<SettingsStore>(),
        payoutChain = mock(),
        watchGuards = FakeWatchGuardState(),
        nodeServiceFgState = NodeServiceFgState(),
        walletSessions = walletSessions,
    )

    private fun createService() = SparkService(keychain, ProfileRemovalStore.inMemoryForTesting(), sdkOpener)

    private fun info() = GetInfoResponse(
        identityPubkey = "pubkey",
        balanceSats = 100_000uL,
        recoverableFundsSats = 0uL,
        tokenBalances = emptyMap(),
        lastSyncedAt = now.epochSeconds.toULong(),
        lastSyncError = null,
    )

    private fun prepared(): PrepareSendPaymentResponse {
        val details = mock<Bolt11InvoiceDetails> {
            on { paymentHash } doReturn PAYMENT_HASH
            on { timestamp }.thenAnswer { now.epochSeconds }
            on { expiry }.thenAnswer { 3_600L }
        }
        return PrepareSendPaymentResponse(
            paymentMethod = SendPaymentMethod.Bolt11Invoice(details, null, 0uL),
            amount = BigInteger.valueOf(100),
            tokenIdentifier = null,
            conversionEstimate = null,
            feePolicy = FeePolicy.FEES_EXCLUDED,
        )
    }
}
