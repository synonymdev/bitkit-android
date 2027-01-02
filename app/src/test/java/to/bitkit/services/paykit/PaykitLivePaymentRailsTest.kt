package to.bitkit.services.paykit

import com.synonym.bitkitcore.AccountUtxo
import com.synonym.bitkitcore.Activity
import com.synonym.bitkitcore.BroadcastException
import com.synonym.bitkitcore.DecodingException
import com.synonym.bitkitcore.LightningActivity
import com.synonym.bitkitcore.LightningInvoice
import com.synonym.bitkitcore.LnurlPayData
import com.synonym.bitkitcore.NetworkType
import com.synonym.bitkitcore.PaykitEndpoint
import com.synonym.bitkitcore.PaykitRoute
import com.synonym.bitkitcore.PaymentState
import com.synonym.bitkitcore.PaymentType
import com.synonym.bitkitcore.PreActivityMetadata
import com.synonym.bitkitcore.PubkySwapRouteQuote
import com.synonym.bitkitcore.Scanner
import com.synonym.paykit.MethodException
import com.synonym.paykit.MethodOutcome
import com.synonym.paykit.MethodPayment
import com.synonym.paykit.RequestId
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.lightningdevkit.ldknode.BestBlock
import org.lightningdevkit.ldknode.Bolt11Invoice
import org.lightningdevkit.ldknode.ConfirmationStatus
import org.lightningdevkit.ldknode.Event
import org.lightningdevkit.ldknode.Network
import org.lightningdevkit.ldknode.NodeException
import org.lightningdevkit.ldknode.NodeStatus
import org.lightningdevkit.ldknode.OutPoint
import org.lightningdevkit.ldknode.PaymentDetails
import org.lightningdevkit.ldknode.PaymentDirection
import org.lightningdevkit.ldknode.PaymentFailureReason
import org.lightningdevkit.ldknode.PaymentKind
import org.lightningdevkit.ldknode.PaymentStatus
import org.lightningdevkit.ldknode.RouteHintHop
import org.lightningdevkit.ldknode.SpendableUtxo
import org.lightningdevkit.ldknode.TransactionDetails
import org.lightningdevkit.ldknode.TxInput
import org.lightningdevkit.ldknode.TxOutput
import org.mockito.kotlin.KInvocationOnMock
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.eq
import org.mockito.kotlin.inOrder
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.spy
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyBlocking
import org.mockito.kotlin.whenever
import to.bitkit.async.ServiceQueue
import to.bitkit.async.appScope
import to.bitkit.data.AppCacheData
import to.bitkit.data.CacheStore
import to.bitkit.data.SettingsData
import to.bitkit.data.SettingsStore
import to.bitkit.data.SparkPayoutChain
import to.bitkit.data.paykit.PaykitWalletStore
import to.bitkit.env.Env
import to.bitkit.ext.create
import to.bitkit.ext.toHex
import to.bitkit.models.BalanceState
import to.bitkit.models.NodeLifecycleState
import to.bitkit.models.PubkyPublicKeyFormat
import to.bitkit.models.WalletScope
import to.bitkit.repositories.ActivityRepo
import to.bitkit.repositories.CurrencyRepo
import to.bitkit.repositories.EarlierSend
import to.bitkit.repositories.LightningRail
import to.bitkit.repositories.LightningRepo
import to.bitkit.repositories.LightningState
import to.bitkit.repositories.LnurlInvoiceTimeoutError
import to.bitkit.repositories.OnchainSendAttempt
import to.bitkit.repositories.OnchainSendBlockedError
import to.bitkit.repositories.OnchainSendEvidence
import to.bitkit.repositories.OnchainSendInput
import to.bitkit.repositories.OnchainSendNotDispatchedError
import to.bitkit.repositories.OnchainSendOutcome
import to.bitkit.repositories.OnchainSendPendingError
import to.bitkit.repositories.PaymentPendingException
import to.bitkit.repositories.PreActivityMetadataRepo
import to.bitkit.repositories.PubkySwapsRouteRepo
import to.bitkit.repositories.QuickPayRepo
import to.bitkit.repositories.SparkLightningSend
import to.bitkit.repositories.SparkReceivedLightning
import to.bitkit.repositories.SparkRepo
import to.bitkit.repositories.SparkState
import to.bitkit.repositories.SparkWithdrawalOutcome
import to.bitkit.repositories.TrezorRepo
import to.bitkit.repositories.WalletRepo
import to.bitkit.services.ActivityService
import to.bitkit.services.CoreService
import to.bitkit.services.LightningService
import to.bitkit.services.OnchainService
import to.bitkit.services.SparkError
import to.bitkit.utils.AppError
import to.bitkit.utils.LdkError
import to.bitkit.utils.ServiceError
import java.io.File
import java.io.IOException
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import breez_sdk_spark.PaymentStatus as SparkPaymentStatus

class PaykitLivePaymentRailsTest {
    companion object {
        private val TXID = "cc".repeat(32)
        private val REPLACEMENT = "dd".repeat(32)
        private val OTHER = "ee".repeat(32)
        private val HASH = "aa".repeat(32)
        private const val ATTEMPT = "attempt"
        private const val SCRIPT = "0014751e76e8199196d454941c45d1b3a323f1433bd6"

        /** The position of `onPrepared` among `LightningRepo.sendOnChain`'s arguments. */
        private const val ON_PREPARED = 20

        /** The position of `onBeforeSend` among `LightningRepo.payInvoiceRecheckedAtSubmission`'s arguments. */
        private const val ON_BEFORE_SEND = 5

        /** The position of `recheckBeforeSend` among `SparkRepo.withdraw`'s arguments. */
        private const val RECHECK_BEFORE_SEND = 6
        private val SAVINGS_SEND =
            PaykitRailOnchainSend(PaykitRailOnchainSend.Route.SAVINGS, "bcrt1qpayee", 1_000uL, startedAtMs = 0L)

        private const val ADDRESS = "bcrt1qw508d6qejxtdg4y5r3zarvary0c5xw7kygt080"
        private val SIGNED = signedTransaction(SCRIPT to 1_000uL, "0014" + "ff".repeat(20) to 5_000uL)
        private val COIN = OnchainSendInput(HASH, 1u)
        private const val NO_SENDS = "{}"
    }

    private lateinit var walletScope: AutoCloseable

    @Before
    fun setUp() {
        walletScope = WalletScope.pushTestOverride("wallet0")
    }

    @After
    fun tearDown() = walletScope.close()

    private fun lnurl(minSendable: ULong, maxSendable: ULong, commentAllowed: UInt? = null) = LnurlPayData(
        uri = "lnurl1payee",
        callback = "https://example.com/pay",
        minSendable = minSendable,
        maxSendable = maxSendable,
        metadataStr = "[]",
        commentAllowed = commentAllowed,
        allowsNostr = false,
        nostrPubkey = null,
    )

    @Test
    fun `an lnurl accepts exactly the routed millisats within its limits`() {
        val limits = PaykitLnurlLimits(minMsats = 1_000uL, maxMsats = 2_000_000uL)

        assertNull(limits.refusal(1_000uL))
        assertNull(limits.refusal(2_000_000uL))
        assertEquals(PaykitPaymentFailure.BELOW_MINIMUM, limits.refusal(999uL))
        assertEquals(PaykitPaymentFailure.ABOVE_MAXIMUM, limits.refusal(2_000_001uL))
        assertEquals(PaykitPaymentFailure.BELOW_MINIMUM, PaykitLnurlLimits(0uL, 1_000uL).refusal(0uL))
        assertEquals(PaykitPaymentFailure.ENDPOINT_UNUSABLE, PaykitLnurlLimits(0uL, 0uL).refusal(1_000uL))
    }

    @Test
    fun `an lnurl fixed to a fraction of a sat takes no whole-sat amount around it`() {
        val limits = PaykitLnurlLimits(minMsats = 500_500uL, maxMsats = 500_500uL)

        assertNull(limits.refusal(500_500uL))
        assertEquals(PaykitPaymentFailure.BELOW_MINIMUM, limits.refusal(500_000uL))
        assertEquals(PaykitPaymentFailure.ABOVE_MAXIMUM, limits.refusal(501_000uL))
        assertEquals(501uL, limits.minimumSats)
    }

    @Test
    fun `an lnurl whose limits don't take the amount is asked for no invoice`() = runTest {
        val repo = mock<LightningRepo>()
        val core = mock<CoreService>()
        whenever(core.decode("lnurl1pay")).thenReturn(Scanner.LnurlPay(lnurl(5_000uL, 2_000_000uL)))
        val rails = rails(repo, core = core)

        val refused = assertFailsWith<PaykitRailNotSent> { rails.invoice("lnurl1pay", 1_000uL) }

        assertEquals(PaykitPaymentFailure.BELOW_MINIMUM to 5uL, refused.failure to refused.minimumSats)
        verify(repo, never()).fetchLnurlInvoice(any(), any(), anyOrNull())
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `an lnurl that tells its limits only after nine seconds is asked for no invoice`() = runTest {
        val repo = mock<LightningRepo>()
        val core = mock<CoreService>()
        val limits = CompletableDeferred<Unit>()
        // As the real call, which goes on without its caller.
        whenever { core.decode("lnurl1pay") }.doSuspendableAnswer {
            withContext(NonCancellable) { limits.await() }
            Scanner.LnurlPay(lnurl(1_000uL, 2_000_000uL))
        }
        val rails = rails(repo, core = core)

        val asking = backgroundScope.async { runCatching { rails.invoice("lnurl1pay", 1_000uL) } }
        advanceTimeBy(9.1.seconds)
        val isOver = asking.isCompleted
        limits.complete(Unit)

        assertIs<LnurlInvoiceTimeoutError>(asking.await().exceptionOrNull())
        assertTrue(isOver)
        verify(repo, never()).fetchLnurlInvoice(any(), any(), anyOrNull())
    }

    @Test
    fun `an endpoint that is no lnurl to pay is unusable, one that couldn't be asked isn't`() = runTest {
        val core = mock<CoreService>()
        whenever(core.decode("broken")).thenAnswer { throw DecodingException.InvalidFormat() }
        whenever(core.decode("offline")).thenAnswer { throw DecodingException.RequestFailed() }
        val rails = rails(mock(), core = core)

        val broken = assertFailsWith<PaykitRailNotSent> { rails.invoice("broken", 1_000uL) }
        assertFailsWith<DecodingException.RequestFailed> { rails.invoice("offline", 1_000uL) }

        assertEquals(PaykitPaymentFailure.ENDPOINT_UNUSABLE, broken.failure)
    }

    /** One that says [told] of an earlier payment of "invoice", and keeps no send as open. */
    private fun repoTelling(told: Result<EarlierSend?>) = mock<LightningRepo>().also {
        whenever { it.earlierSend("invoice", HASH) }.thenReturn(told)
        whenever { it.isNodeSendOpen(any()) }.thenReturn(false)
        whenever { it.isKeptSparkSendOpen(any()) }.thenReturn(false)
    }

    private fun activityTelling(row: Result<Activity?> = Result.success(null)) = mock<ActivityRepo>().also {
        whenever { it.getActivity(any(), any()) }.thenReturn(row)
    }

    private fun quickPayTelling(isOpen: Boolean = false) = mock<QuickPayRepo>().also {
        whenever { it.hasOpen(any()) }.thenReturn(isOpen)
    }

    private suspend fun earlierSend(
        told: Result<EarlierSend?>,
        row: Result<Activity?> = Result.success(null),
        quickPay: QuickPayRepo = quickPayTelling(),
    ) = rails(repoTelling(told), activity = activityTelling(row), quickPay = quickPay).earlierSend("invoice", HASH)

    @Test
    fun `an earlier payment of an invoice is told from what the wallet knows of it`() = runTest {
        val told = mapOf(
            EarlierSend.Pending(HASH) to PaykitRailPayment.Status.PENDING,
            EarlierSend.Paid(HASH) to PaykitRailPayment.Status.SUCCEEDED,
            null to null,
        )
        for ((earlier, status) in told) {
            assertEquals(status, earlierSend(Result.success(earlier)))
        }

        assertFailsWith<AppError> { earlierSend(Result.failure(AppError("offline"))) }
    }

    @Test
    fun `an invoice its activity shows as sent has that payment, also while no rail can tell`() = runTest {
        val offline = Result.failure<EarlierSend?>(AppError("offline"))
        val sent = mapOf(
            PaymentState.SUCCEEDED to PaykitRailPayment.Status.SUCCEEDED,
            PaymentState.PENDING to PaykitRailPayment.Status.PENDING,
        )
        for ((state, status) in sent) {
            assertEquals(status, earlierSend(offline, Result.success(lightningRow(state))), "$state")
        }

        val others = listOf(
            lightningRow(PaymentState.FAILED),
            lightningRow(PaymentState.SUCCEEDED, PaymentType.RECEIVED),
        ).map { Result.success(it) } + Result.failure(AppError("unreadable"))
        for (row in others) {
            assertFailsWith<AppError>("$row") { earlierSend(offline, row) }
            assertNull(earlierSend(Result.success(null), row), "$row")
            val paid = earlierSend(Result.success(EarlierSend.Paid(HASH)), row)
            assertEquals(PaykitRailPayment.Status.SUCCEEDED, paid, "$row")
        }
    }

    private fun lightningRow(state: PaymentState, type: PaymentType = PaymentType.SENT) = Activity.Lightning(
        LightningActivity.create(
            id = HASH,
            txType = type,
            status = state,
            value = 1uL,
            invoice = "invoice",
            timestamp = 1uL,
        )
    )

    @Test
    fun `an invoice whose QuickPay is still open has a pending payment, whatever the rails know`() = runTest {
        for (told in listOf(Result.success(null), Result.failure(AppError("offline")))) {
            val status = earlierSend(told, quickPay = quickPayTelling(isOpen = true))
            assertEquals(PaykitRailPayment.Status.PENDING, status, "$told")
        }

        // One that can't be looked for leaves it to the rails.
        val unreadable = mock<QuickPayRepo>()
        whenever { unreadable.hasOpen(any()) }.doSuspendableAnswer { throw AppError("unreadable") }
        assertNull(earlierSend(Result.success(null), quickPay = unreadable))
    }

    @Test
    fun `an invoice given to a rail that can't tell its end now has a pending payment`() = runTest {
        val repo = repoTelling(Result.failure(AppError("offline")))
        val rails = rails(repo, activity = activityTelling(), quickPay = quickPayTelling())

        whenever(repo.isNodeSendOpen(HASH)).thenReturn(true)
        assertEquals(PaykitRailPayment.Status.PENDING, rails.earlierSend("invoice", HASH))

        whenever(repo.isNodeSendOpen(HASH)).thenReturn(false)
        whenever(repo.isKeptSparkSendOpen(HASH)).thenReturn(true)
        assertEquals(PaykitRailPayment.Status.PENDING, rails.earlierSend("invoice", HASH))

        // Spark's own answer says more than what was kept.
        whenever(repo.earlierSend("invoice", HASH)).thenReturn(Result.success(null))
        assertNull(rails.earlierSend("invoice", HASH))
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `an earlier payment of an invoice that isn't told within three seconds is unknown`() = runTest {
        val repo = repoTelling(Result.success(null))
        whenever(repo.earlierSend("invoice", HASH)).doSuspendableAnswer { awaitCancellation() }
        val rails = rails(repo, activity = activityTelling(), quickPay = quickPayTelling())

        assertFailsWith<AppError> { rails.earlierSend("invoice", HASH) }

        assertEquals(3.seconds.inWholeMilliseconds, currentTime)
    }

    @Test
    fun `an invoice that can't be paid says why before anything is asked`() {
        val repo = mock<LightningRepo>()
        whenever(repo.canRouteWithoutHints("payee")).thenReturn(true)
        val rails = rails(repo)

        assertNull(rails.refusal(bolt11(), 1_000uL))
        assertNull(rails.refusal(bolt11(msats = 1_000uL), 1_000uL))
        assertNull(rails.refusal(bolt11(msats = 1_000uL), null))
        assertEquals(PaykitPaymentFailure.INVOICE_MISMATCH, rails.refusal(bolt11(msats = 1_001uL), 1_000uL))
        assertEquals(PaykitPaymentFailure.INVOICE_EXPIRED, rails.refusal(bolt11(isExpired = true), 1_000uL))
        assertEquals(
            PaykitPaymentFailure.ENDPOINT_UNUSABLE,
            rails.refusal(bolt11(network = Network.BITCOIN), 1_000uL),
        )
    }

    @Test
    fun `an invoice without route hints needs a payee the wallet can reach`() {
        val repo = mock<LightningRepo>()
        whenever(repo.canRouteWithoutHints("payee")).thenReturn(false)
        val rails = rails(repo)

        assertEquals(PaykitPaymentFailure.ENDPOINT_UNUSABLE, rails.refusal(bolt11(), 1_000uL))
        assertNull(rails.refusal(bolt11(hints = listOf(listOf(mock()))), 1_000uL))
        verify(repo, times(1)).canRouteWithoutHints(any())
    }

    private fun bolt11(
        msats: ULong? = null,
        isExpired: Boolean = false,
        network: Network = Env.network,
        hints: List<List<RouteHintHop>> = emptyList(),
    ) = mock<Bolt11Invoice> {
        on { amountMilliSatoshis() } doReturn msats
        on { isExpired() } doReturn isExpired
        on { network() } doReturn network
        on { routeHints() } doReturn hints
        on { recoverPayeePubKey() } doReturn "payee"
    }

    @Test
    fun `an lnurl gets as much of a comment as it takes`() {
        val data = lnurl(1_000uL, 2_000_000uL, commentAllowed = 5u)

        assertEquals("Thank", PaykitLivePaymentRails.acceptedComment(data, "Thanks a lot"))
        assertEquals("abcd", PaykitLivePaymentRails.acceptedComment(data, "abcd😀"), "Half an emoji is no character")
        assertNull(PaykitLivePaymentRails.acceptedComment(data, "     "))
        assertNull(PaykitLivePaymentRails.acceptedComment(data, null))
        assertNull(PaykitLivePaymentRails.acceptedComment(lnurl(1_000uL, 2_000_000uL), "Thanks a lot"))
    }

    @Test
    fun `a comment shows on the payment unless its invoice says something itself`() = runTest {
        val activity = mock<ActivityRepo>()
        val sut = rails(mock(), activity = activity)

        sut.keepComment(invoice(description = "Coffee"), "Thanks")
        sut.labelled("010203", emptyList()) { it() }
        verifyBlocking(activity, never()) { savePendingLightningMessage(any(), any()) }

        sut.keepComment(invoice(description = ""), "Thanks")
        sut.labelled("010203", emptyList()) { setLabels ->
            setLabels()
            verifyBlocking(activity) { savePendingLightningMessage("010203", "Thanks") }
        }
    }

    private fun invoice(description: String) = LightningInvoice(
        bolt11 = "bolt11",
        paymentHash = byteArrayOf(1, 2, 3),
        amountSatoshis = 1_000uL,
        timestampSeconds = 0uL,
        expirySeconds = 86_400uL,
        isExpired = false,
        description = description,
        networkType = NetworkType.REGTEST,
        payeeNodeId = null,
    )

    @Test
    fun `the tags and the comment of a payment are taken back only when nothing went out`() = runTest {
        WalletScope.pushTestOverride("wallet0").use {
            val activity = mock<ActivityRepo>()
            val metadata = mock<PreActivityMetadataRepo>()
            val sut = rails(mock(), activity = activity, metadata = metadata, comments = mapOf(HASH to "Thanks"))
            val tags = listOf("coffee")
            val invoice = invoice(description = "")

            sut.labelled(HASH, tags) { setLabels ->
                setLabels()
                verifyBlocking(metadata) {
                    savePreActivityMetadata(
                        id = eq(HASH),
                        paymentHash = eq(HASH),
                        txId = anyOrNull(),
                        address = eq(""),
                        isReceive = eq(false),
                        tags = eq(tags),
                        feeRate = anyOrNull(),
                        isTransfer = any(),
                        channelId = anyOrNull(),
                        walletId = any(),
                    )
                }
            }
            verifyBlocking(activity) { setLightningMessageIfEmpty(HASH, "Thanks") }

            assertFailsWith<PaymentPendingException> {
                sut.labelled(HASH, tags) { setLabels ->
                    setLabels()
                    throw PaymentPendingException(HASH)
                }
            }
            verifyBlocking(metadata, never()) { deletePreActivityMetadata(any()) }
            verifyBlocking(activity, never()) { clearPendingLightningMessage(any()) }

            sut.keepComment(invoice, "Thanks")
            val hash = invoice.paymentHash.toHex()
            assertFailsWith<PaykitRailNotSent> {
                sut.labelled(hash, tags) { setLabels ->
                    setLabels()
                    throw PaykitRailNotSent("refused")
                }
            }
            verifyBlocking(metadata) { deletePreActivityMetadata(hash) }
            verifyBlocking(activity) { clearPendingLightningMessage(hash) }
        }
    }

    @Test
    fun `a refused retry leaves the tags and the comment of the payment still pending`() = runTest {
        WalletScope.pushTestOverride("wallet0").use {
            val invoice = invoice(description = "")
            val hash = invoice.paymentHash.toHex()
            val activity = mock<ActivityRepo>()
            val metadata = mock<PreActivityMetadataRepo>()
            val earlier = mock<PreActivityMetadata>()
            whenever(metadata.getPreActivityMetadata(hash)).thenReturn(Result.success(earlier))
            val sut = rails(mock(), activity = activity, metadata = metadata, comments = mapOf(hash to "Rent"))

            sut.keepComment(invoice, "Food")
            assertFailsWith<PaykitRailNotSent> {
                sut.labelled(hash, listOf("food")) { setLabels ->
                    setLabels()
                    throw PaykitRailNotSent("already paid")
                }
            }

            verifyBlocking(metadata) { addPreActivityMetadata(earlier) }
            verifyBlocking(metadata, never()) { deletePreActivityMetadata(any()) }
            val comments = argumentCaptor<String>()
            verifyBlocking(activity, times(2)) { savePendingLightningMessage(eq(hash), comments.capture()) }
            assertEquals(listOf("Food", "Rent"), comments.allValues)
            verifyBlocking(activity, never()) { clearPendingLightningMessage(any()) }
        }
    }

    @Test
    fun `a refused retry without tags or a comment leaves those of the payment still pending`() = runTest {
        val activity = mock<ActivityRepo>()
        val metadata = mock<PreActivityMetadataRepo>()
        val sut = rails(mock(), activity = activity, metadata = metadata, comments = mapOf(HASH to "Rent"))

        assertFailsWith<PaykitRailNotSent> {
            sut.labelled(HASH, emptyList()) { setLabels ->
                setLabels()
                throw PaykitRailNotSent("already paid")
            }
        }

        verifyBlocking(metadata, never()) { deletePreActivityMetadata(any()) }
        verifyBlocking(activity, never()) { clearPendingLightningMessage(any()) }
    }

    @Test
    fun `a payment gets its tags and its comment only once its last check passed`() = runTest {
        WalletScope.pushTestOverride("wallet0").use {
            val invoice = invoice(description = "")
            val hash = invoice.paymentHash.toHex()
            val repo = mock<LightningRepo>()
            val steps = mutableListOf<String>()
            val activity = mock<ActivityRepo> {
                onBlocking { savePendingLightningMessage(any(), any()) } doAnswer {
                    steps += "comment"
                    Result.success(Unit)
                }
            }
            val metadata = mock<PreActivityMetadataRepo>()
            whenever(metadata.getPreActivityMetadata(any(), any())).thenReturn(Result.success(null))
            whenever(
                metadata.savePreActivityMetadata(
                    any(), anyOrNull(), anyOrNull(), any(), any(), any(), anyOrNull(), any(), anyOrNull(), any(),
                )
            ).doSuspendableAnswer {
                steps += "tags"
                Result.success(Unit)
            }
            val sut = rails(repo, activity = activity, metadata = metadata)
            suspend fun pay(check: (PaykitLightningSubmission) -> Unit) {
                sut.keepComment(invoice, "Food")
                sut.labelled(hash, listOf("food")) {
                    sut.submit(hash, "bolt11", null, "refused", onAdmitted = it, beforeSubmit = check)
                }
            }

            // The wallet stops it for an earlier payment of the invoice, whose activity would take them.
            stubPayInvoice(repo, Result.failure(PaymentPendingException(hash)), checks = 1)
            assertFailsWith<PaykitRailNotSent> { pay {} }
            stubPayInvoice(repo, Result.failure(ServiceError.PaymentStoppedAtSubmission()))
            assertFailsWith<PaykitRailNotSent> { pay { throw PaykitRailNotSent("closed") } }
            assertEquals(emptyList(), steps)
            verifyBlocking(metadata, never()) { deletePreActivityMetadata(any()) }
            verifyBlocking(activity, never()) { clearPendingLightningMessage(any()) }

            // Spark asks once more before it repeats a try.
            stubPayInvoice(repo, checks = 3)
            pay { steps += "check" }
            assertEquals(listOf("check", "comment", "tags", "check", "check"), steps)
        }
    }

    private val savings = PaykitRailOnchainSend(PaykitRailOnchainSend.Route.SAVINGS, ADDRESS, 1_000uL, startedAtMs = 0L)

    @Test
    fun `a savings send the journal holds is settled by its evidence`() {
        val pending = attempt(txid = TXID, candidates = listOf(TXID))

        assertEquals(
            PaykitRailOnchainStatus.Pending,
            PaykitLivePaymentRails.savingsStatus(savings, TXID, pending, null),
        )
        assertEquals(
            PaykitRailOnchainStatus.Sent(REPLACEMENT),
            PaykitLivePaymentRails.savingsStatus(
                savings,
                TXID,
                attempt(REPLACEMENT, listOf(TXID, REPLACEMENT), evidence = OnchainSendEvidence.Accepted),
                null,
            ),
        )
    }

    @Test
    fun `a released savings send stays pending until its txid confirms, even once the wallet no longer knows it`() {
        val other = attempt(txid = REPLACEMENT, candidates = listOf(REPLACEMENT))

        assertEquals(PaykitRailOnchainStatus.Pending, PaykitLivePaymentRails.savingsStatus(savings, TXID, other, null))
        assertEquals(
            PaykitRailOnchainStatus.Pending,
            PaykitLivePaymentRails.savingsStatus(savings, TXID, null, emptyList()),
        )
        assertEquals(
            PaykitRailOnchainStatus.Pending,
            PaykitLivePaymentRails.savingsStatus(savings, TXID, null, listOf(payment(ConfirmationStatus.Unconfirmed))),
        )
        assertEquals(
            PaykitRailOnchainStatus.Sent(TXID),
            PaykitLivePaymentRails.savingsStatus(
                savings,
                TXID,
                null,
                listOf(payment(ConfirmationStatus.Confirmed("00".repeat(32), height = 1u, timestamp = 1uL))),
            ),
        )
    }

    @Test
    fun `a savings send that went out again is paid by whichever try confirms`() {
        val retried = savings.copy(retriedTxids = listOf(TXID, REPLACEMENT))
        val confirmed = ConfirmationStatus.Confirmed("00".repeat(32), height = 1u, timestamp = 1uL)

        assertEquals(
            PaykitRailOnchainStatus.Sent(REPLACEMENT),
            PaykitLivePaymentRails.savingsStatus(retried, TXID, null, listOf(payment(confirmed, txid = REPLACEMENT))),
        )
    }

    @Test
    fun `a canceled savings send is unpaid only once its coins' way back can't be replaced`() {
        val confirmed = ConfirmationStatus.Confirmed("00".repeat(32), height = 1u, timestamp = 1uL)
        val canceled = savings.copy(released = true, releaseTxid = REPLACEMENT)
        val held = attempt(txid = TXID, candidates = listOf(TXID))
        fun status(
            send: PaykitRailOnchainSend,
            current: OnchainSendAttempt?,
            vararg payments: PaymentDetails,
            tip: UInt? = 6u,
        ) = PaykitLivePaymentRails.savingsStatus(send, TXID, current, payments.toList(), tipHeight = tip)

        assertEquals(PaykitRailOnchainStatus.Pending, status(canceled, null))
        assertEquals(
            PaykitRailOnchainStatus.Pending,
            status(canceled, null, payment(ConfirmationStatus.Unconfirmed, txid = REPLACEMENT)),
        )
        // The wallet still holds it, so the cancellation didn't finish.
        assertEquals(PaykitRailOnchainStatus.Pending, status(canceled, held, payment(confirmed, txid = REPLACEMENT)))
        assertEquals(PaykitRailOnchainStatus.Failed, status(canceled, null, payment(confirmed, txid = REPLACEMENT)))
        // Its block can still be replaced, and then a try can confirm after all.
        for (tip in listOf(null, 0u, 5u)) {
            val early = status(canceled, null, payment(confirmed, txid = REPLACEMENT), tip = tip)
            assertEquals(PaykitRailOnchainStatus.Pending, early, "$tip")
        }
        // A try that confirmed after all paid it, whatever was canceled.
        assertEquals(PaykitRailOnchainStatus.Sent(TXID), status(canceled, null, payment(confirmed, txid = TXID)))
        val retried = canceled.copy(retriedTxids = listOf(TXID, OTHER))
        assertEquals(PaykitRailOnchainStatus.Sent(OTHER), status(retried, null, payment(confirmed, txid = OTHER)))
    }

    @Test
    fun `an interrupted savings payment ends paid by its retry, or unpaid once its cancellation confirmed`() = runTest {
        for (isCanceled in listOf(false, true)) {
            val repo = runningNode()
            // The wallet lost sight of the transaction right as it went out.
            stubPreparedSend(repo) {
                it.getArgument<suspend (String) -> Unit>(ON_PREPARED)(TXID)
                Result.failure(OnchainSendPendingError(AppError("connection lost"), TXID))
            }
            val sut = rails(repo, service = serviceAt(6u), store = sendsStore())
            val request = openRequest()
            val journal = journalOf(request)
            val requests = mock<PaykitWalletRequests>()
            whenever(requests.journal).thenReturn(journal)
            whenever(requests.incomingRequests()).thenReturn(listOf(request))
            whenever(requests.isPayeeBlocked(request)).thenReturn(false)
            val scope = appScope(Dispatchers.Unconfined, "PaykitLivePaymentRailsTest")
            val method = PaykitWalletPaymentMethod(sut, usdt = null, journal = journal, scope = scope)
            val retry = PaykitSavingsRetry(requests, sut, repo, Clock.System)
            suspend fun outcome(held: OnchainSendAttempt?, vararg payments: PaymentDetails): MethodOutcome? {
                whenever(repo.currentOnchainSendAttempt()).thenReturn(held)
                whenever(repo.listPaymentsOrNull()).thenReturn(payments.toList())
                return method.payment(ATTEMPT)
            }

            assertFailsWith<PaykitRailInDoubt> {
                sut.sendOnchain(ADDRESS, 1_000uL, 1u, false, null, ATTEMPT, "") {}
            }
            val refused = attempt(TXID, listOf(TXID), OnchainSendEvidence.Rejected).copy(address = ADDRESS)
            assertEquals(MethodOutcome.Pending, outcome(refused))
            assertTrue(retry.isOffered(refused))

            val confirmed = confirmed(height = 1u, timestamp = 1uL)
            if (isCanceled) {
                val canceled = refused.copy(releaseApproved = true, releaseTxid = REPLACEMENT)
                retry.noteReleased(canceled)

                assertFalse(retry.isOffered(canceled))
                assertFailsWith<OnchainSendBlockedError> { retry.authorize(canceled) }
                assertEquals(MethodOutcome.Pending, outcome(canceled))
                val unconfirmed = payment(ConfirmationStatus.Unconfirmed, txid = REPLACEMENT)
                assertEquals(MethodOutcome.Pending, outcome(null, unconfirmed))
                assertEquals(MethodOutcome.Failed, outcome(null, payment(confirmed, txid = REPLACEMENT)))
            } else {
                val again = refused.copy(txid = REPLACEMENT, candidateTxids = listOf(TXID, REPLACEMENT))
                retry.authorize(again)

                assertEquals(MethodOutcome.Pending, outcome(again))
                assertIs<MethodOutcome.Paid>(outcome(null, payment(confirmed, txid = REPLACEMENT)))
                assertEquals(REPLACEMENT, journal.attempt(ATTEMPT)?.txid)
            }
            assertFalse(retry.isOffered(refused), "an ended payment never goes out again")
        }
    }

    @Test
    fun `a savings payment restored without its request never goes out again, but can be canceled`() = runTest {
        val sut = rails(mock(), store = sendsStore())
        val requests = mock<PaykitWalletRequests>()
        val journalFile = File.createTempFile("journal", ".json").apply { delete() }
        val journal = PaykitJsonFile(journalFile, ListSerializer(PaykitMethodAttempt.serializer())) { emptyList() }
        whenever(requests.journal).thenReturn(PaykitMethodJournal(journal))
        whenever(requests.incomingRequests()).thenReturn(emptyList())
        val retry = PaykitSavingsRetry(requests, sut, mock(), Clock.System)
        val restored = attempt(TXID, listOf(TXID), OnchainSendEvidence.Rejected).copy(restoredFromBackup = true)

        assertTrue(retry.isPaykitSend(restored))
        assertFalse(retry.isOffered(restored))
        assertFailsWith<OnchainSendBlockedError> { retry.authorize(restored) }
        assertFailsWith<OnchainSendBlockedError> { retry.submissionCheck(restored) }
        retry.noteReleased(restored.copy(releaseApproved = true, releaseTxid = REPLACEMENT))
    }

    @Test
    fun `a savings payment canceled after a coin of it was spent stays pending until that is final`() = runTest {
        val repo = mock<LightningRepo>()
        val spend = TransactionDetails(
            amountSats = 0L,
            inputs = listOf(TxInput(HASH, 1u, "", emptyList(), 0u)),
            outputs = emptyList(),
        )
        val other = TransactionDetails(
            amountSats = 0L,
            inputs = listOf(TxInput(HASH, 2u, "", emptyList(), 0u)),
            outputs = emptyList(),
        )
        val service = serviceAt(6u)
        whenever(service.getTransactionDetails(eq(REPLACEMENT), any())).thenReturn(spend)
        whenever(service.getTransactionDetails(eq(OTHER), any())).thenReturn(other)
        val sut = rails(repo, service = service, store = sendsStore(savings.copy(candidateTxid = TXID)))
        val confirmed = confirmed(height = 1u, timestamp = 1uL)
        suspend fun status(vararg payments: PaymentDetails): PaykitRailOnchainStatus {
            whenever(repo.listPaymentsOrNull()).thenReturn(payments.toList())
            return sut.onchainSend(ATTEMPT)
        }

        // The wallet let go of it with nothing to take its coins back, as one was no longer spendable.
        sut.noteSavingsReleased(ATTEMPT, releaseTxid = null, inputs = listOf(COIN))

        assertEquals(PaykitRailOnchainStatus.Pending, status())
        assertEquals(
            PaykitRailOnchainStatus.Pending,
            status(payment(ConfirmationStatus.Unconfirmed, txid = REPLACEMENT), payment(confirmed, txid = OTHER)),
        )
        val early = confirmed(height = 2u, timestamp = 1uL)
        assertEquals(PaykitRailOnchainStatus.Pending, status(payment(early, txid = REPLACEMENT)))
        assertEquals(PaykitRailOnchainStatus.Failed, status(payment(confirmed, txid = REPLACEMENT)))
        assertEquals(PaykitRailOnchainStatus.Sent(TXID), status(payment(confirmed)))
    }

    @Test
    fun `blocks added or taken away while the payments are read don't end a canceled savings payment`() = runTest {
        val repo = mock<LightningRepo>()
        val service = serviceAt(5u)
        val fewer = serviceAt(5u).status
        val more = serviceAt(6u).status
        var later = more
        val sut = rails(repo, service = service, store = sendsStore(savings.copy(candidateTxid = TXID)))
        val release = payment(confirmed(height = 1u, timestamp = 1uL), txid = REPLACEMENT)
        whenever(repo.listPaymentsOrNull()).doSuspendableAnswer {
            whenever(service.status).thenReturn(later)
            listOf(release)
        }
        sut.noteSavingsReleased(ATTEMPT, releaseTxid = REPLACEMENT, inputs = emptyList())

        assertEquals(PaykitRailOnchainStatus.Pending, sut.onchainSend(ATTEMPT))
        later = fewer
        assertEquals(PaykitRailOnchainStatus.Pending, sut.onchainSend(ATTEMPT))
        whenever(service.status).thenReturn(more)
        later = more
        assertEquals(PaykitRailOnchainStatus.Failed, sut.onchainSend(ATTEMPT))
    }

    @Test
    fun `a payment both rails list is settled by a success, else held open by a pending one`() {
        val succeeded = PaykitRailPayment(PaykitRailPayment.Status.SUCCEEDED, "preimage", 1L)
        val pending = PaykitRailPayment(PaykitRailPayment.Status.PENDING, null, null)
        val node = PaykitRailPayment(PaykitRailPayment.Status.FAILED, null, 2L, rail = LightningRail.Ldk)
        val spark = PaykitRailPayment(PaykitRailPayment.Status.FAILED, null, 3L, rail = LightningRail.Spark)

        for (rail in LightningRail.entries) {
            assertEquals(succeeded, PaykitLivePaymentRails.combined(node, succeeded, rail))
            assertEquals(succeeded, PaykitLivePaymentRails.combined(pending, succeeded, rail))
            assertEquals(pending, PaykitLivePaymentRails.combined(node, pending, rail))
            assertEquals(pending, PaykitLivePaymentRails.combined(pending, spark, rail))
            assertNull(PaykitLivePaymentRails.combined(null, null, rail))
        }
    }

    @Test
    fun `a payment that failed is judged by the wallet that sent it, never by the other one's earlier try`() {
        val node = PaykitRailPayment(PaykitRailPayment.Status.FAILED, null, 2L, rail = LightningRail.Ldk)
        val spark = PaykitRailPayment(PaykitRailPayment.Status.FAILED, null, 3L, rail = LightningRail.Spark)

        assertEquals(node, PaykitLivePaymentRails.combined(node, spark, LightningRail.Ldk))
        assertEquals(spark, PaykitLivePaymentRails.combined(node, spark, LightningRail.Spark))
        assertNull(PaykitLivePaymentRails.combined(null, spark, LightningRail.Ldk))
        assertNull(PaykitLivePaymentRails.combined(node, null, LightningRail.Spark))
    }

    @Test
    fun `a refused send went nowhere when no rail knows it, or a one-time invoice's only try failed`() {
        val failed = PaykitRailPayment(PaykitRailPayment.Status.FAILED, null, null)
        val pending = PaykitRailPayment(PaykitRailPayment.Status.PENDING, null, null)

        assertTrue(PaykitLivePaymentRails.isUnsent(null, isFreshInvoice = false))
        assertFalse(PaykitLivePaymentRails.isUnsent(failed, isFreshInvoice = false))
        assertTrue(PaykitLivePaymentRails.isUnsent(failed, isFreshInvoice = true))
        assertFalse(PaykitLivePaymentRails.isUnsent(pending, isFreshInvoice = true))
    }

    @Test
    fun `a lightning send passes on the most it may pay in routing fees`() = runTest {
        val repo = mock<LightningRepo>()
        stubPayInvoice(repo)

        rails(repo).submit(HASH, "bolt11", sats = null, reason = "refused", maxRoutingFeeMsat = 10_000uL)

        verifyBlocking(repo) {
            payInvoiceRecheckedAtSubmission(eq("bolt11"), anyOrNull(), anyOrNull(), eq(10_000uL), eq(false), any())
        }
    }

    @Test
    fun `an invoice an earlier send paid is not this send's, also when the node refuses the repeat`() = runTest {
        val repo = mock<LightningRepo>()
        whenever(repo.listPaymentsOrNull()).thenReturn(listOf(bolt11Payment(PaymentStatus.SUCCEEDED)))
        whenever(repo.sparkLightningSend(HASH)).thenReturn(SparkLightningSend.NotFound)
        val sut = rails(repo)
        var submissions = 0

        // The wallet answers with the earlier payment, without ever asking whether this one may leave.
        stubPayInvoice(repo, checks = 0)
        val paid = assertFailsWith<PaykitRailNotSent> { sut.submit(HASH, "bolt11", null, "refused") { submissions++ } }
        assertEquals(PaykitPaymentFailure.ALREADY_PAID, paid.failure)
        assertEquals(0, submissions)

        stubPayInvoice(repo, Result.failure(LdkError(NodeException.DuplicatePayment("duplicate"))))
        val refused = assertFailsWith<PaykitRailNotSent> { sut.submit(HASH, "bolt11", null, "refused") }
        assertEquals(PaykitPaymentFailure.ALREADY_PAID, refused.failure)
    }

    @Test
    fun `an invoice an earlier send may still pay is refused as pending, also when the node refuses it`() = runTest {
        val repo = mock<LightningRepo>()
        whenever(repo.sparkLightningSend(HASH)).thenReturn(SparkLightningSend.NotFound)
        val sut = rails(repo)
        val duplicate = LdkError(NodeException.DuplicatePayment("duplicate"))
        var submissions = 0
        suspend fun failure(): PaykitPaymentFailure? = assertFailsWith<PaykitRailNotSent> {
            sut.submit(HASH, "bolt11", null, "refused") { submissions++ }
        }.failure

        stubPayInvoice(repo, Result.failure(PaymentPendingException(HASH)), checks = 0)
        assertEquals(PaykitPaymentFailure.INVOICE_PENDING, failure())
        assertEquals(0, submissions)

        val records = mapOf(
            PaymentStatus.PENDING to PaykitPaymentFailure.INVOICE_PENDING,
            PaymentStatus.SUCCEEDED to PaykitPaymentFailure.ALREADY_PAID,
            PaymentStatus.FAILED to null,
        )
        for ((status, expected) in records) {
            whenever(repo.listPaymentsOrNull()).thenReturn(listOf(bolt11Payment(status)))
            stubPayInvoice(repo, Result.failure(PaymentPendingException(HASH, duplicate)))
            assertEquals(expected, failure(), "$status")
        }

        whenever(repo.listPaymentsOrNull()).thenReturn(emptyList())
        stubPayInvoice(repo, Result.failure(duplicate))
        assertNull(failure(), "the wallet's own invoice")
    }

    @Test
    fun `a send that stops before it leaves sent nothing, whatever an earlier send of its invoice did`() = runTest {
        val repo = mock<LightningRepo>()
        whenever(repo.listPaymentsOrNull()).thenReturn(null)
        whenever(repo.sparkLightningSend(HASH)).thenReturn(SparkLightningSend.Unavailable)
        val sut = rails(repo)

        stubPayInvoice(repo, Result.failure(PaymentPendingException(HASH)), checks = 1)
        assertFailsWith<PaykitRailNotSent> { sut.submit(HASH, "bolt11", null, "refused") }

        // Once it may have left, a rail that can't list its payments leaves it open.
        stubPayInvoice(repo, Result.failure(PaymentPendingException(HASH)))
        assertFailsWith<PaymentPendingException> { sut.submit(HASH, "bolt11", null, "refused") }
    }

    @Test
    fun `an invoice a spark payment in doubt may still pay is left to that payment`() = runTest {
        val repo = mock<LightningRepo>()
        whenever(repo.sparkLightningSend(HASH)).thenReturn(SparkLightningSend.Found(SparkPaymentStatus.PENDING, null))
        val answers = stubPayInvoice(repo, Result.failure(ServiceError.PaymentStoppedAtSubmission()), checks = 1)
        var submissions = 0
        var admissions = 0

        val refused = assertFailsWith<PaykitRailNotSent> {
            rails(repo).submit(HASH, "bolt11", null, "refused", onAdmitted = { admissions++ }) { submissions++ }
        }

        assertEquals(listOf(false), answers)
        assertEquals(0 to 0, submissions to admissions, "the request neither claimed the invoice nor set its tags")
        assertEquals(PaykitPaymentFailure.INVOICE_PENDING, refused.failure)
    }

    @Test
    fun `an invoice a spark payment completed for meanwhile is refused as paid already`() = runTest {
        val repo = mock<LightningRepo>()
        whenever(repo.sparkLightningSend(HASH)).thenReturn(SparkLightningSend.Found(SparkPaymentStatus.COMPLETED, null))
        val answers = stubPayInvoice(repo, Result.failure(ServiceError.PaymentStoppedAtSubmission()), checks = 1)
        var submissions = 0
        var admissions = 0

        val refused = assertFailsWith<PaykitRailNotSent> {
            rails(repo).submit(HASH, "bolt11", null, "refused", onAdmitted = { admissions++ }) { submissions++ }
        }

        assertEquals(listOf(false), answers)
        assertEquals(0 to 0, submissions to admissions, "the request neither claimed the invoice nor set its tags")
        assertEquals(PaykitPaymentFailure.ALREADY_PAID, refused.failure)
    }

    @Test
    fun `an invoice without an amount is paid a fraction of a sat as the whole sats its review showed`() = runTest {
        val repo = mock<LightningRepo>()
        stubPayInvoice(repo)
        val sut = spy(rails(repo))
        doReturn(HASH).whenever(sut).paymentHash("bolt11")
        doReturn(null).whenever(sut).invoiceMsats("bolt11")

        for ((msats, sats) in listOf(20_000uL to 20uL, 20_001uL to 21uL)) {
            sut.payLightning("bolt11", msats, null, emptyList()) {}

            verifyBlocking(repo) {
                payInvoiceRecheckedAtSubmission(eq("bolt11"), eq(sats), anyOrNull(), anyOrNull(), any(), any())
            }
        }
    }

    @Test
    fun `a payment is checked with the current send limit`() = runTest {
        // Shown is Spark's part alone, as an older read can publish it again right after the refresh.
        val wallet = walletShowing(sats = 1_000uL, current = 50_000uL)
        val stage = PaykitPaymentPlanStage()
        val sut = rails(runningNode(), sparkWithoutBalance(), wallet = wallet, stage = stage)

        val plan = PaykitPaymentPlan(rail = PaykitMethodAttempt.Rail.LIGHTNING, amountSats = 20_000uL)
        assertEquals(50_000uL, stage.plans.during(plan) { sut.spendableSats().lightning })
    }

    @Test
    fun `without a payment the shown send limit is read and stays`() = runTest {
        val wallet = walletShowing(sats = 50_000uL, current = 0uL)
        val stage = PaykitPaymentPlanStage()
        val sut = rails(runningNode(), sparkWithoutBalance(), wallet = wallet, stage = stage)

        assertEquals(50_000uL, stage.plans.previewing(PaykitPreview()) { sut.spendableSats().lightning })
        assertEquals(50_000uL, sut.lightningSpendableSats())
        verify(wallet, never()).refreshMaxSendLightning()
    }

    private fun sparkWithoutBalance() = mock<SparkRepo> { on { state } doReturn MutableStateFlow(SparkState()) }

    private fun walletShowing(sats: ULong, current: ULong) = mock<WalletRepo> {
        on { balanceState } doReturn MutableStateFlow(BalanceState(maxSendLightningSats = sats))
        on { refreshMaxSendLightning() } doReturn BalanceState(maxSendLightningSats = current)
    }

    @Test
    fun `a payment for spark alone is sent with that limit`() = runTest {
        val repo = mock<LightningRepo>()
        stubPayInvoice(repo)
        val sut = spy(rails(repo))
        doReturn(HASH).whenever(sut).paymentHash("bolt11")
        doReturn(1_000uL).whenever(sut).invoiceMsats("bolt11")

        sut.payLightning("bolt11", 1_000uL, null, emptyList(), sparkOnly = true) {}

        verifyBlocking(repo) {
            payInvoiceRecheckedAtSubmission(eq("bolt11"), anyOrNull(), anyOrNull(), anyOrNull(), eq(true), any())
        }
    }

    /** A node that starts, whose list comes only once it runs. */
    private suspend fun startingNode() = mock<LightningRepo> {
        on { lightningState } doReturn
            MutableStateFlow(LightningState(nodeLifecycleState = NodeLifecycleState.Starting))
    }.also { whenever(it.listPaymentsOrNull()).doSuspendableAnswer { awaitCancellation() } }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `a payment that left on spark is looked up while the node starts, without its list`() = runTest {
        val repo = startingNode()
        val shown = mapOf(
            SparkLightningSend.Found(SparkPaymentStatus.COMPLETED, "preimage") to PaykitRailPayment.Status.SUCCEEDED,
            SparkLightningSend.Found(SparkPaymentStatus.FAILED, null) to PaykitRailPayment.Status.PENDING,
            SparkLightningSend.NotFound to PaykitRailPayment.Status.PENDING,
            SparkLightningSend.Unavailable to PaykitRailPayment.Status.PENDING,
        )
        for ((send, status) in shown) {
            whenever(repo.sparkLightningSend(HASH)).thenReturn(send)

            val lookup = backgroundScope.async { rails(repo).lightningPayment(HASH, LightningRail.Spark) }
            runCurrent()

            assertTrue(lookup.isCompleted, "The look-up waited for the node")
            assertEquals(status, lookup.await()?.status, "$send")
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `a payment spark has paid is told without the list of a running node`() = runTest {
        val repo = runningNode()
        // A wallet sync is under way.
        whenever(repo.listPaymentsOrNull()).doSuspendableAnswer { awaitCancellation() }
        whenever(repo.sparkLightningSend(HASH))
            .thenReturn(SparkLightningSend.Found(SparkPaymentStatus.COMPLETED, "preimage"))

        val lookup = backgroundScope.async { rails(repo).lightningPayment(HASH, LightningRail.Spark) }
        runCurrent()

        assertTrue(lookup.isCompleted, "The look-up waited for the node")
        val payment = lookup.await()
        assertEquals(PaykitRailPayment.Status.SUCCEEDED, payment?.status)
        assertEquals("preimage", payment?.preimage)
        assertEquals(LightningRail.Spark, payment?.rail)
        verify(repo, never()).paidNodeSend(any())
        verify(repo, never()).listPaymentsOrNull()
    }

    @Test
    fun `a payment spark ends while the node lists its payments is told as paid`() = runTest {
        val repo = runningNode()
        whenever(repo.listPaymentsOrNull()).thenReturn(emptyList())
        whenever(repo.sparkLightningSend(HASH)).thenReturn(
            SparkLightningSend.Found(SparkPaymentStatus.PENDING, null),
            SparkLightningSend.Found(SparkPaymentStatus.COMPLETED, "preimage"),
        )

        val payment = rails(repo).lightningPayment(HASH, LightningRail.Spark)

        assertEquals(PaykitRailPayment.Status.SUCCEEDED, payment?.status)
        val order = inOrder(repo)
        order.verify(repo).sparkLightningSend(HASH)
        order.verify(repo).listPaymentsOrNull()
        order.verify(repo).sparkLightningSend(HASH)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `a spark send unanswered while the node starts stays open`() = runTest {
        val repo = startingNode()
        whenever(repo.sparkLightningSend(HASH)).thenReturn(SparkLightningSend.NotFound)
        whenever(repo.canListSparkPayments()).thenReturn(true)
        stubPayInvoice(repo, Result.failure(SparkError.SendRefused("no answer")), rail = LightningRail.Spark)

        val send = backgroundScope.async { runCatching { rails(repo).submit(HASH, "bolt11", null, "refused") } }
        runCurrent()

        assertTrue(send.isCompleted, "The send waited for the node")
        assertIs<SparkError.SendRefused>(send.await().exceptionOrNull())
    }

    @Test
    fun `a payment and a swap's hold are checked again before spark repeats a try`() = runTest {
        val repo = mock<LightningRepo>()
        whenever(repo.sparkLightningSend(HASH)).thenReturn(SparkLightningSend.NotFound)
        val sut = spy(rails(repo))
        doReturn(HASH).whenever(sut).paymentHash("bolt11")
        doReturn(1_000uL).whenever(sut).invoiceMsats("bolt11")
        val sends = listOf<suspend (() -> Unit) -> Unit>(
            { check -> sut.payLightning("bolt11", 1_000uL, null, emptyList()) { check() } },
            { check -> sut.payHold("bolt11", null, emptyList(), check) },
        )

        for (send in sends) {
            var isEnded = false
            var answers = emptyList<Boolean>()
            whenever(repo.payInvoiceRecheckedAtSubmission(any(), anyOrNull(), anyOrNull(), anyOrNull(), any(), any()))
                .doSuspendableAnswer {
                    val mayLeave = it.getArgument<suspend (LightningRail) -> Boolean>(ON_BEFORE_SEND)
                    answers = listOf(mayLeave(LightningRail.Spark), mayLeave(LightningRail.Spark))
                    isEnded = true
                    answers += mayLeave(LightningRail.Spark)
                    Result.success(HASH)
                }

            send { if (isEnded) throw PaykitRailNotSent("request ended") }

            assertEquals(listOf(true, true, false), answers)
        }
    }

    @Test
    fun `a lightning send refused right before it leaves is stopped and fails with that refusal`() = runTest {
        val repo = mock<LightningRepo>()
        val answers = stubPayInvoice(repo, Result.failure(ServiceError.PaymentStoppedAtSubmission()))

        val refusal = assertFailsWith<PaykitRailNotSent> {
            rails(repo).submit(HASH, "bolt11", null, "refused") { throw PaykitRailNotSent("closed") }
        }

        assertEquals("closed", refusal.reason)
        assertEquals(listOf(true, false), answers)
    }

    @Test
    fun `the check before a lightning send is told the wallet and the node's record of an earlier try`() = runTest {
        val cases = listOf(
            PaykitLightningSubmission(LightningRail.Ldk, nodeRecordMs = null) to null,
            PaykitLightningSubmission(LightningRail.Ldk, nodeRecordMs = 7_000L) to 7uL,
            PaykitLightningSubmission(LightningRail.Spark, nodeRecordMs = null) to 7uL,
        )
        for ((expected, failedAt) in cases) {
            val repo = mock<LightningRepo>()
            whenever(repo.nodePayment(HASH)).thenReturn(failedAt?.let { bolt11Payment(PaymentStatus.FAILED, it) })
            stubPayInvoice(repo, rail = expected.rail)
            val submissions = mutableListOf<PaykitLightningSubmission>()

            rails(repo).submit(HASH, "bolt11", null, "refused") { submissions += it }

            // Nothing is on its way yet as it is asked first.
            assertEquals(listOf(expected.copy(isLeaving = false), expected), submissions)
        }
    }

    @Test
    fun `a payment the node may have sent but couldn't record stays open`() = runTest {
        val repo = mock<LightningRepo>()
        whenever(repo.listPaymentsOrNull()).thenReturn(emptyList())
        whenever(repo.sparkLightningSend(HASH)).thenReturn(SparkLightningSend.NotFound)
        whenever(repo.canListSparkPayments()).thenReturn(true)
        val sut = rails(repo)

        stubPayInvoice(repo, Result.failure(PaymentPendingException(HASH)))
        assertFailsWith<PaymentPendingException> { sut.submit(HASH, "bolt11", null, "refused") }

        stubPayInvoice(repo, Result.failure(LdkError(NodeException.InvalidInvoice("refused"))))
        assertFailsWith<PaykitRailNotSent> { sut.submit(HASH, "bolt11", null, "refused") }
    }

    @Test
    fun `a send the node refuses before it leaves sent nothing, also when an earlier try of it failed`() = runTest {
        val repo = mock<LightningRepo>()
        whenever(repo.sparkLightningSend(HASH)).thenReturn(SparkLightningSend.Found(SparkPaymentStatus.FAILED, null))
        val sut = rails(repo)
        val refusals = listOf(
            NodeException.NotRunning("refused"),
            NodeException.InvalidInvoice("refused"),
            NodeException.InvalidAmount("refused"),
            NodeException.PaymentSendingFailed("refused"),
        )
        // The node lists its own earlier try, or nothing once it stopped.
        for (listed in listOf(listOf(bolt11Payment(PaymentStatus.FAILED)), null)) {
            whenever(repo.listPaymentsOrNull()).thenReturn(listed)
            for (refusal in refusals) {
                stubPayInvoice(repo, Result.failure(LdkError(refusal)))
                assertFailsWith<PaykitRailNotSent>("$refusal") { sut.submit(HASH, "bolt11", null, "refused") }
            }
        }
    }

    @Test
    fun `a send the node stopped before it got it sent nothing, unless spark may have sent it`() = runTest {
        val repo = runningNode()
        whenever(repo.sparkLightningSend(HASH)).thenReturn(SparkLightningSend.NotFound)
        whenever(repo.canListSparkPayments()).thenReturn(true)
        // A stopped node lists nothing.
        whenever(repo.listPaymentsOrNull()).thenReturn(null)
        val sut = rails(repo)
        for (error in listOf(ServiceError.NodeNotSetup(), AppError(ServiceError.NodeNotSetup()))) {
            stubPayInvoice(repo, Result.failure(error))
            assertFailsWith<PaykitRailNotSent>("$error") { sut.submit(HASH, "bolt11", null, "refused") }
        }

        // Spark is stopped by what the node lists before it tries again, while its first try may be out.
        for (checks in listOf(2, 3)) {
            stubPayInvoice(repo, Result.failure(ServiceError.NodeNotStarted()), checks, LightningRail.Spark)
            assertFailsWith<ServiceError.NodeNotStarted>("$checks") { sut.submit(HASH, "bolt11", null, "refused") }
        }
    }

    @Test
    fun `a send spark refuses sent nothing, also when the node failed the invoice before`() = runTest {
        val repo = runningNode()
        whenever(repo.listPaymentsOrNull()).thenReturn(listOf(bolt11Payment(PaymentStatus.FAILED)))
        whenever(repo.sparkLightningSend(HASH)).thenReturn(SparkLightningSend.NotFound)
        whenever(repo.canListSparkPayments()).thenReturn(true)
        stubPayInvoice(repo, Result.failure(SparkError.SendRefused("refused")), rail = LightningRail.Spark)

        assertFailsWith<PaykitRailNotSent> { rails(repo).submit(HASH, "bolt11", null, "refused") }
    }

    @Test
    fun `a node payment the app died in ends unpaid only once the node's own record says so`() = runTest {
        val repo = runningNode()
        val journal = lightningJournal(createdAtMs = 5_000L, LightningRail.Ldk, earlierNodeRecordMs = 7_000L)
        val scope = appScope(Dispatchers.Unconfined, "PaykitLivePaymentRailsTest")
        val method = PaykitWalletPaymentMethod(rails(repo), usdt = null, journal = journal, scope = scope)
        suspend fun outcome(node: PaymentDetails?, spark: SparkLightningSend): MethodOutcome? {
            whenever(repo.listPaymentsOrNull()).thenReturn(listOfNotNull(node))
            whenever(repo.sparkLightningSend(HASH)).thenReturn(spark)
            return method.payment(ATTEMPT)
        }
        val sparkFailed = SparkLightningSend.Found(SparkPaymentStatus.FAILED, null)

        // An earlier try of the invoice, which either wallet may list as failed, says nothing of this send.
        val earlier = bolt11Payment(PaymentStatus.FAILED, updatedAt = 7uL)
        assertEquals(MethodOutcome.Pending, outcome(earlier, SparkLightningSend.NotFound))
        assertEquals(MethodOutcome.Pending, outcome(earlier, sparkFailed))
        assertEquals(MethodOutcome.Pending, outcome(node = null, sparkFailed))
        assertEquals(MethodOutcome.Pending, outcome(node = null, SparkLightningSend.NotFound))

        val own = bolt11Payment(PaymentStatus.FAILED, updatedAt = 9uL)
        assertEquals(MethodOutcome.Failed, outcome(own, sparkFailed))
    }

    @Test
    fun `a spark payment the app died in ends unpaid only once both wallets can list and lack it`() = runTest {
        val repo = runningNode()
        val spark = mock<SparkRepo>()
        whenever(spark.mayLackPayments(madeAt = 5L)).thenReturn(false)
        val journal = lightningJournal(createdAtMs = 5_000L, LightningRail.Spark)
        val scope = appScope(Dispatchers.Unconfined, "PaykitLivePaymentRailsTest")
        val method = PaykitWalletPaymentMethod(rails(repo, spark), usdt = null, journal = journal, scope = scope)
        suspend fun outcome(node: List<PaymentDetails>?, spark: SparkLightningSend): MethodOutcome? {
            whenever(repo.listPaymentsOrNull()).thenReturn(node)
            whenever(repo.sparkLightningSend(HASH)).thenReturn(spark)
            return method.payment(ATTEMPT)
        }

        assertEquals(MethodOutcome.Pending, outcome(node = null, SparkLightningSend.NotFound))
        assertEquals(MethodOutcome.Pending, outcome(emptyList(), SparkLightningSend.Unavailable))
        assertEquals(
            MethodOutcome.Pending,
            outcome(emptyList(), SparkLightningSend.Found(SparkPaymentStatus.PENDING, null)),
        )
        assertEquals(MethodOutcome.Failed, outcome(emptyList(), SparkLightningSend.NotFound))
    }

    @Test
    fun `a spark payment never ends on the node's failure of an earlier try`() = runTest {
        val repo = runningNode()
        val spark = mock<SparkRepo>()
        whenever(repo.listPaymentsOrNull()).thenReturn(listOf(bolt11Payment(PaymentStatus.FAILED, updatedAt = 7uL)))
        val journal = lightningJournal(createdAtMs = 5_000L, LightningRail.Spark)
        val events = MutableSharedFlow<Event>()
        val rails = rails(repo, spark, events = events)
        val scope = appScope(Dispatchers.Unconfined, "PaykitLivePaymentRailsTest")
        val method = PaykitWalletPaymentMethod(rails, usdt = null, journal = journal, scope = scope)
        stubPayInvoice(repo)
        rails.submit(HASH, "bolt11", sats = null, reason = "refused")
        events.emit(Event.PaymentFailed(HASH, HASH, PaymentFailureReason.RETRIES_EXHAUSTED))

        // Spark's list can lack a payment made before a restore.
        whenever(repo.sparkLightningSend(HASH)).thenReturn(SparkLightningSend.NotFound)
        whenever(spark.mayLackPayments(madeAt = 5L)).thenReturn(true)
        assertEquals(MethodOutcome.Pending, method.payment(ATTEMPT))

        whenever(repo.sparkLightningSend(HASH)).thenReturn(SparkLightningSend.Found(SparkPaymentStatus.FAILED, null))
        assertEquals(MethodOutcome.Failed, method.payment(ATTEMPT))
        assertNull(journal.attempt(ATTEMPT)?.failure)
    }

    @Test
    fun `a spark failure is not final while the node can't list its payments`() = runTest {
        val repo = runningNode()
        whenever(repo.listPaymentsOrNull()).thenReturn(null)
        whenever(repo.sparkLightningSend(HASH)).thenReturn(SparkLightningSend.Found(SparkPaymentStatus.FAILED, null))
        val sut = rails(repo)

        assertEquals(PaykitRailPayment.Status.PENDING, sut.lightningPayment(HASH, LightningRail.Spark)?.status)

        whenever(repo.listPaymentsOrNull()).thenReturn(emptyList())
        assertEquals(PaykitRailPayment.Status.FAILED, sut.lightningPayment(HASH, LightningRail.Spark)?.status)
    }

    @Test
    fun `a payment the node made is paid without its list of all payments`() = runTest {
        val repo = mock<LightningRepo>()
        whenever(repo.paidNodeSend(HASH)).thenReturn(bolt11Payment(PaymentStatus.SUCCEEDED, updatedAt = 9uL))
        // A wallet sync is under way.
        whenever(repo.listPaymentsOrNull()).doSuspendableAnswer { awaitCancellation() }
        whenever(repo.sparkLightningSend(HASH)).thenReturn(SparkLightningSend.NotFound)

        val payment = withTimeoutOrNull(1.seconds) { rails(repo).lightningPayment(HASH, LightningRail.Ldk) }

        assertEquals(PaykitRailPayment.Status.SUCCEEDED, payment?.status)
        assertEquals(9_000L, payment?.timestampMs)
    }

    @Test
    fun `a failed lightning payment carries the reason the node gave`() = runTest {
        val repo = mock<LightningRepo>()
        val events = MutableSharedFlow<Event>()
        stubPayInvoice(repo)
        whenever(repo.listPaymentsOrNull()).thenReturn(listOf(bolt11Payment(PaymentStatus.FAILED)))
        whenever(repo.sparkLightningSend(HASH)).thenReturn(SparkLightningSend.NotFound)
        val sut = rails(repo, events = events)

        sut.submit(HASH, "bolt11", sats = null, reason = "refused")
        assertNull(sut.lightningPayment(HASH, LightningRail.Ldk)?.failure)
        events.emit(Event.PaymentFailed(HASH, HASH, PaymentFailureReason.RETRIES_EXHAUSTED))

        assertEquals(PaykitPaymentFailure.RETRIES_EXHAUSTED, sut.lightningPayment(HASH, LightningRail.Ldk)?.failure)

        // The next try doesn't show the reason the one before ended with.
        sut.submit(HASH, "bolt11", sats = null, reason = "refused")
        assertNull(sut.lightningPayment(HASH, LightningRail.Ldk)?.failure)
    }

    @Test
    fun `a node attempt listed after a failed one is judged by the pending or paid retry`() = runTest {
        val repo = mock<LightningRepo>()
        whenever(repo.sparkLightningSend(HASH)).thenReturn(SparkLightningSend.NotFound)
        val sut = rails(repo)

        whenever(repo.listPaymentsOrNull())
            .thenReturn(listOf(bolt11Payment(PaymentStatus.PENDING), bolt11Payment(PaymentStatus.FAILED)))
        assertEquals(PaykitRailPayment.Status.PENDING, sut.lightningPayment(HASH, LightningRail.Ldk)?.status)

        whenever(repo.listPaymentsOrNull())
            .thenReturn(listOf(bolt11Payment(PaymentStatus.SUCCEEDED), bolt11Payment(PaymentStatus.FAILED)))
        assertEquals(PaykitRailPayment.Status.SUCCEEDED, sut.lightningPayment(HASH, LightningRail.Ldk)?.status)
    }

    @Test
    fun `a lightning receive proves a payment only for at least the proof's amount`() = runTest {
        val repo = mock<LightningRepo>()
        val received = PaymentDetails(
            id = HASH,
            kind = PaymentKind.Bolt11(hash = HASH, preimage = null, secret = null, description = null, bolt11 = "b"),
            amountMsat = 1_000_000uL,
            feePaidMsat = null,
            direction = PaymentDirection.INBOUND,
            status = PaymentStatus.SUCCEEDED,
            latestUpdateTimestamp = 7uL,
        )
        whenever(repo.listPaymentsOrNull()).thenReturn(listOf(received))
        val sut = rails(repo)

        assertEquals(7_000L, sut.receivedLightning(HASH, 1_000_000uL))
        assertNull(sut.receivedLightning(HASH, 1_000_001uL))
    }

    @Test
    fun `payments to the request's script count together once confirmed, from the one that reaches the amount`() =
        runTest {
            val repo = mock<LightningRepo>()
            val part = payment(confirmed(height = 1u, timestamp = 7uL), PaymentDirection.INBOUND)
            val rest = payment(confirmed(height = 2u, timestamp = 9uL), PaymentDirection.INBOUND, REPLACEMENT)
            whenever(repo.listPaymentsOrNull()).thenReturn(listOf(rest, part))
            val service = transactions(
                TXID to listOf(output(SCRIPT, 400L), output("0014ff", 5_000L), output(SCRIPT, 200L)),
                REPLACEMENT to listOf(output(SCRIPT, 400L)),
            )
            val sut = rails(repo, service = service)

            assertEquals(7_000L, sut.receivedOnchain(SCRIPT, 600uL)?.confirmedAtMs)
            assertEquals(9_000L, sut.receivedOnchain(SCRIPT, 1_000uL)?.confirmedAtMs)
            assertNull(sut.receivedOnchain(SCRIPT, 1_001uL))
            assertNull(sut.receivedOnchain("0014ee", 1uL))
        }

    @Test
    fun `a request's payment is the one that reached the amount, not a later one to the same address`() = runTest {
        val repo = mock<LightningRepo>()
        val first = payment(confirmed(height = 1u, timestamp = 7uL), PaymentDirection.INBOUND)
        val second = payment(confirmed(height = 2u, timestamp = 9uL), PaymentDirection.INBOUND, REPLACEMENT)
        whenever(repo.listPaymentsOrNull()).thenReturn(listOf(second, first))
        val paid = listOf(output(SCRIPT, 1_000L))
        val sut = rails(repo, service = transactions(TXID to paid, REPLACEMENT to paid))

        assertEquals(listOf(TXID), sut.receivedOnchain(SCRIPT, 1_000uL)?.txids)
        assertEquals(listOf(TXID, REPLACEMENT), sut.receivedOnchain(SCRIPT, 1_001uL)?.txids)
    }

    @Test
    fun `a payment that covers the request paid it alone, whatever its own or an earlier block brought`() = runTest {
        for (partHeight in listOf(1u, 2u)) {
            val part = payment(confirmed(height = partHeight, timestamp = 7uL), PaymentDirection.INBOUND)
            val whole = payment(confirmed(height = 2u, timestamp = 7uL), PaymentDirection.INBOUND, REPLACEMENT)
            for (listed in listOf(listOf(part, whole), listOf(whole, part))) {
                val repo = mock<LightningRepo>()
                whenever(repo.listPaymentsOrNull()).thenReturn(listed)
                val service = transactions(
                    TXID to listOf(output(SCRIPT, 2_222L)),
                    REPLACEMENT to listOf(output(SCRIPT, 10_000L)),
                )
                val sut = rails(repo, service = service)

                assertEquals(listOf(REPLACEMENT), sut.receivedOnchain(SCRIPT, 10_000uL)?.txids)
                assertEquals(setOf(TXID, REPLACEMENT), sut.receivedOnchain(SCRIPT, 12_222uL)?.txids?.toSet())
            }
        }
    }

    @Test
    fun `only the payments a request's amount needs paid it`() = runTest {
        fun part(txid: String, height: UInt, sats: Long) = Triple(txid, height, sats)
        val cases = listOf(
            // The largest of a block first.
            listOf(part("aa", 2u, 1_000L), part("bb", 2u, 4_000L), part("cc", 2u, 6_000L)) to listOf("cc", "bb"),
            // The smallest that covers what an earlier block left open.
            listOf(part("aa", 2u, 2_222L), part("bb", 2u, 4_000L), part("cc", 1u, 6_000L)) to listOf("cc", "bb"),
            // The smallest that covers it all.
            listOf(part("aa", 2u, 12_222L), part("bb", 2u, 10_000L)) to listOf("bb"),
            // The lowest ID of equal ones.
            listOf(part("bb", 2u, 10_000L), part("aa", 2u, 10_000L)) to listOf("aa"),
            // Nor an earlier one it doesn't need.
            listOf(part("aa", 1u, 1_000L), part("bb", 1u, 6_000L), part("cc", 2u, 4_000L)) to listOf("bb", "cc"),
        )
        for ((parts, paidBy) in cases) {
            for (listed in listOf(parts, parts.reversed())) {
                val payments = listed.map { (txid, height, _) ->
                    payment(confirmed(height, timestamp = height.toULong()), PaymentDirection.INBOUND, txid)
                }
                val repo = mock<LightningRepo> { onBlocking { listPaymentsOrNull() } doReturn payments }
                val paid = listed.map { (txid, _, sats) -> txid to listOf(output(SCRIPT, sats)) }
                val sut = rails(repo, service = transactions(*paid.toTypedArray()))

                assertEquals(PaykitOnchainReceived(2_000L, paidBy), sut.receivedOnchain(SCRIPT, 10_000uL))
            }
        }
    }

    @Test
    fun `an address was paid when the node, spark or the activity shows a payment to it`() = runTest {
        val repo = mock<LightningRepo>()
        val spark = mock<SparkRepo>()
        val history = mock<ActivityService>()
        val service = transactions(TXID to listOf(output("0014ff", 5_000L), output(SCRIPT, 1_000L)))
        val status = mock<NodeStatus> { on { latestOnchainWalletSyncTimestamp } doReturn 1uL }
        whenever(service.status).thenReturn(status)
        whenever(repo.listPaymentsOrNull()).thenReturn(emptyList())
        whenever(spark.hasWithdrawnTo(ADDRESS)).thenReturn(false)
        whenever(spark.mayLackPayments()).thenReturn(false)
        whenever(history.hasSentOnchainTo(ADDRESS)).thenReturn(false)
        val sut = rails(repo, spark, service, history = history)
        assertFalse(sut.hasPaid(ADDRESS))

        whenever(repo.listPaymentsOrNull()).thenReturn(listOf(payment(ConfirmationStatus.Unconfirmed)))
        assertTrue(sut.hasPaid(ADDRESS))

        // Received there, or no longer in the mempool or a block.
        whenever(repo.listPaymentsOrNull()).thenReturn(
            listOf(
                payment(ConfirmationStatus.Unconfirmed, PaymentDirection.INBOUND),
                payment(ConfirmationStatus.Unconfirmed, PaymentDirection.OUTBOUND, REPLACEMENT),
            )
        )
        assertFalse(sut.hasPaid(ADDRESS))

        whenever(spark.hasWithdrawnTo(ADDRESS)).thenReturn(true)
        assertTrue(sut.hasPaid(ADDRESS))

        whenever(spark.hasWithdrawnTo(ADDRESS)).thenReturn(false)
        whenever(history.hasSentOnchainTo(ADDRESS)).thenReturn(true)
        assertTrue(sut.hasPaid(ADDRESS))
    }

    @Test
    fun `whether an address was paid can't be told before the node and spark read their history`() = runTest {
        val repo = mock<LightningRepo>()
        val spark = mock<SparkRepo>()
        val history = mock<ActivityService>()
        val service = mock<LightningService>()
        var syncedAt: ULong? = 1uL
        val status = mock<NodeStatus> { on { latestOnchainWalletSyncTimestamp } doAnswer { syncedAt } }
        whenever(service.status).thenReturn(status)
        whenever(repo.listPaymentsOrNull()).thenReturn(emptyList())
        whenever(spark.hasWithdrawnTo(ADDRESS)).thenReturn(null)
        whenever(spark.mayLackPayments()).thenReturn(false)
        whenever(history.hasSentOnchainTo(ADDRESS)).thenReturn(false)
        val sut = rails(repo, spark, service, history = history)
        assertFailsWith<PaykitRailUnavailable> { sut.hasPaid(ADDRESS) }

        whenever(spark.hasWithdrawnTo(ADDRESS)).thenReturn(false)
        assertFalse(sut.hasPaid(ADDRESS))

        syncedAt = null
        assertFailsWith<PaykitRailUnavailable> { sut.hasPaid(ADDRESS) }

        syncedAt = 1uL
        whenever(repo.listPaymentsOrNull()).thenReturn(null)
        assertFailsWith<PaykitRailUnavailable> { sut.hasPaid(ADDRESS) }
    }

    @Test
    fun `a restored wallet whose spark lists nothing counts an address as paid once anyone paid it`() = runTest {
        val repo = mock<LightningRepo>()
        val spark = mock<SparkRepo>()
        val history = mock<ActivityService>()
        val onchain = mock<OnchainService>()
        val service = mock<LightningService>()
        val status = mock<NodeStatus> { on { latestOnchainWalletSyncTimestamp } doReturn 1uL }
        whenever(service.status).thenReturn(status)
        whenever(repo.listPaymentsOrNull()).thenReturn(emptyList())
        // Spark synced, which it reports also when it couldn't read what the wallet paid before the restore.
        whenever(spark.hasWithdrawnTo(ADDRESS)).thenReturn(false)
        whenever(spark.mayLackPayments()).thenReturn(true)
        whenever(history.hasSentOnchainTo(ADDRESS)).thenReturn(false)
        val sut = rails(repo, spark, service, onchain = onchain, history = history)

        whenever(onchain.isUsed(eq(ADDRESS), any(), anyOrNull())).thenReturn(true)
        assertTrue(sut.hasPaid(ADDRESS))

        whenever(onchain.isUsed(eq(ADDRESS), any(), anyOrNull())).thenReturn(false)
        assertFalse(sut.hasPaid(ADDRESS))

        whenever(onchain.isUsed(eq(ADDRESS), any(), anyOrNull())).thenThrow(IllegalStateException("offline"))
        assertFailsWith<IllegalStateException> { sut.hasPaid(ADDRESS) }

        whenever(spark.mayLackPayments()).thenReturn(false)
        assertFalse(sut.hasPaid(ADDRESS))
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `a quote from spending that never comes ends as no route`() = runTest {
        val spark = mock<SparkRepo> {
            onBlocking { withdrawalRouteLeg(any(), any()) } doSuspendableAnswer { awaitCancellation() }
        }
        val sut = rails(mock(), spark, store = sendsStore())

        val quote = sut.spendingOnchainQuote(ADDRESS, 2_000uL, contact = null, isRequest = true)

        assertEquals(PaykitSpendingQuote.NoRoute, quote)
        assertEquals(3.minutes.inWholeMilliseconds, testScheduler.currentTime)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `an electrum server that never answers ends the lookup before paykit stops waiting`() = runTest {
        val repo = mock<LightningRepo> { onBlocking { listPaymentsOrNull() } doReturn emptyList() }
        val status = mock<NodeStatus> { on { latestOnchainWalletSyncTimestamp } doReturn 1uL }
        val service = mock<LightningService> { on { this.status } doReturn status }
        val spark = mock<SparkRepo> {
            onBlocking { hasWithdrawnTo(ADDRESS) } doReturn false
            onBlocking { mayLackPayments() } doReturn true
        }
        val history = mock<ActivityService> { onBlocking { hasSentOnchainTo(ADDRESS) } doReturn false }
        val onchain = mock<OnchainService> {
            onBlocking { isUsed(eq(ADDRESS), any(), anyOrNull()) } doSuspendableAnswer { awaitCancellation() }
        }

        assertFailsWith<PaykitRailUnavailable> {
            rails(repo, spark, service, onchain = onchain, history = history).hasPaid(ADDRESS)
        }

        assertEquals(10.seconds.inWholeMilliseconds, testScheduler.currentTime)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `a lookup that runs in the core queue ends in time too`() = runTest {
        val repo = mock<LightningRepo> { onBlocking { listPaymentsOrNull() } doReturn emptyList() }
        val status = mock<NodeStatus> { on { latestOnchainWalletSyncTimestamp } doReturn 1uL }
        val service = mock<LightningService> { on { this.status } doReturn status }
        val spark = mock<SparkRepo> {
            onBlocking { hasWithdrawnTo(ADDRESS) } doReturn false
            onBlocking { mayLackPayments() } doReturn true
        }
        val history = mock<ActivityService> { onBlocking { hasSentOnchainTo(ADDRESS) } doReturn false }
        val asked = CompletableDeferred<Unit>()
        val answer = CompletableDeferred<Boolean>()
        val onchain = mock<OnchainService> {
            onBlocking { isUsed(eq(ADDRESS), any(), anyOrNull()) } doSuspendableAnswer {
                ServiceQueue.CORE.background {
                    asked.complete(Unit)
                    answer.await()
                }
            }
        }

        val sut = rails(repo, spark, service, onchain = onchain, history = history)
        val paid = async { runCatching { sut.hasPaid(ADDRESS) } }
        asked.await()
        advanceTimeBy(11.seconds)
        val hasEnded = paid.isCompleted
        answer.complete(false)

        assertTrue(hasEnded, "Still waiting for the server")
        assertTrue(paid.await().exceptionOrNull() is PaykitRailUnavailable)
    }

    @Test
    fun `the wallet looks once for a payment it doesn't see yet, however often it is asked`() = runTest {
        val repo = mock<LightningRepo>()
        val sut = rails(repo, service = transactions(TXID to listOf(output(SCRIPT, 1_000L))))
        whenever(repo.sync()).thenReturn(Result.success(LightningRepo.SyncRun.Synced))
        whenever(repo.listPaymentsOrNull()).thenReturn(emptyList())

        repeat(3) { sut.lookForOnchain(SCRIPT, ATTEMPT) }
        verifyBlocking(repo) { sync() }
        sut.lookForOnchain("0014ee", "another")
        verifyBlocking(repo, times(2)) { sync() }

        // Only its block is missing, which a look doesn't bring.
        whenever(repo.listPaymentsOrNull())
            .thenReturn(listOf(payment(ConfirmationStatus.Unconfirmed, PaymentDirection.INBOUND)))
        sut.lookForOnchain(SCRIPT, "seen")
        verifyBlocking(repo, times(2)) { sync() }

        // One to another address is another payment.
        sut.lookForOnchain("0014ee", "elsewhere")
        verifyBlocking(repo, times(3)) { sync() }

        // A payment of its own to that address isn't the payer's.
        whenever(repo.listPaymentsOrNull()).thenReturn(listOf(payment(ConfirmationStatus.Unconfirmed)))
        sut.lookForOnchain(SCRIPT, "own")
        verifyBlocking(repo, times(4)) { sync() }
    }

    @Test
    fun `the wallet looks for no payment once it closed, also while its payments are read`() = runTest {
        val repo = mock<LightningRepo>()
        var isOpen = true
        whenever(repo.listPaymentsOrNull()).thenAnswer {
            isOpen = false
            emptyList<PaymentDetails>()
        }

        rails(repo).lookForOnchain(SCRIPT, ATTEMPT) { isOpen }

        verifyBlocking(repo) { listPaymentsOrNull() }
        verifyBlocking(repo, never()) { sync() }
    }

    @Test
    fun `an on-chain receive counts only when confirmed and not sent by this wallet`() = runTest {
        val repo = mock<LightningRepo>()
        val sut = rails(repo, service = transactions(TXID to listOf(output(SCRIPT, 1_000L))))

        whenever(repo.listPaymentsOrNull())
            .thenReturn(listOf(payment(ConfirmationStatus.Unconfirmed, PaymentDirection.INBOUND)))
        assertNull(sut.receivedOnchain(SCRIPT, 1_000uL))

        // A self-send to the request's address is the wallet's own funds, not a payment received.
        whenever(repo.listPaymentsOrNull()).thenReturn(listOf(payment(confirmed(height = 1u, timestamp = 7uL))))
        assertNull(sut.receivedOnchain(SCRIPT, 1_000uL))

        whenever(repo.listPaymentsOrNull()).thenReturn(null)
        assertFailsWith<PaykitRailUnavailable> { sut.receivedOnchain(SCRIPT, 1_000uL) }
    }

    @Test
    fun `a payment to the request's script still counts after the wallet spent it`() = runTest {
        val repo = mock<LightningRepo>()
        val received = payment(confirmed(height = 1u, timestamp = 7uL), PaymentDirection.INBOUND)
        val spent = payment(confirmed(height = 2u, timestamp = 9uL), PaymentDirection.OUTBOUND, REPLACEMENT)
        whenever(repo.listPaymentsOrNull()).thenReturn(listOf(spent, received))
        val service = transactions(
            TXID to listOf(output(SCRIPT, 1_000L)),
            REPLACEMENT to listOf(output("0014ff", 900L)),
        )
        val sut = rails(repo, service = service)

        assertEquals(7_000L, sut.receivedOnchain(SCRIPT, 1_000uL)?.confirmedAtMs)
        // The address's balance is 0 by now, so it is never what the check asks for.
        verifyBlocking(repo, never()) { getAddressBalance(any()) }
    }

    @Test
    fun `an on-chain receive whose outputs sum past the largest amount still proves the payment`() = runTest {
        val repo = mock<LightningRepo>()
        whenever(repo.listPaymentsOrNull())
            .thenReturn(listOf(payment(confirmed(height = 1u, timestamp = 7uL), PaymentDirection.INBOUND)))
        // Summed without saturating, these wrap to 0.
        val outputs = listOf(output(SCRIPT, Long.MAX_VALUE), output(SCRIPT, Long.MAX_VALUE), output(SCRIPT, 2L))
        val sut = rails(repo, service = transactions(TXID to outputs))

        assertEquals(7_000L, sut.receivedOnchain(SCRIPT, 1_000uL)?.confirmedAtMs)
    }

    @Test
    fun `a spark receive proves a payment only for the proof's amount rounded up to whole sats`() = runTest {
        val repo = mock<LightningRepo>()
        whenever(repo.listPaymentsOrNull()).thenReturn(emptyList())
        val spark = mock<SparkRepo>()
        whenever(spark.receivedLightning()).thenReturn(mapOf(HASH to SparkReceivedLightning(1_000uL, 9uL)))
        val sut = rails(repo, spark)

        assertNotNull(sut.receivedLightning(HASH, 999_001uL))
        assertEquals(9_000L, sut.receivedLightning(HASH, 1_000_000uL))
        assertNull(sut.receivedLightning(HASH, 1_000_001uL))
    }

    @Test
    fun `a lightning receive not found is missing only while both rails can list theirs`() = runTest {
        val repo = mock<LightningRepo>()
        val spark = mock<SparkRepo>()
        val sut = rails(repo, spark)
        whenever(repo.listPaymentsOrNull()).thenReturn(emptyList())
        whenever(spark.receivedLightning()).thenReturn(emptyMap())
        assertNull(sut.receivedLightning(HASH, 1_000uL))

        whenever(spark.receivedLightning()).thenReturn(null)
        assertFailsWith<PaykitRailUnavailable> { sut.receivedLightning(HASH, 1_000uL) }

        whenever(repo.listPaymentsOrNull()).thenReturn(null)
        whenever(spark.receivedLightning()).thenReturn(emptyMap())
        assertFailsWith<PaykitRailUnavailable> { sut.receivedLightning(HASH, 1_000uL) }

        whenever(spark.receivedLightning()).thenReturn(mapOf(HASH to SparkReceivedLightning(1uL, 9uL)))
        assertEquals(9_000L, sut.receivedLightning(HASH, 1_000uL))
    }

    @Test
    fun `an on-chain receive the wallet can't read leaves too small a sum open, not missing`() = runTest {
        val repo = mock<LightningRepo>()
        val read = payment(confirmed(height = 1u, timestamp = 7uL), PaymentDirection.INBOUND)
        val unread = payment(confirmed(height = 2u, timestamp = 9uL), PaymentDirection.INBOUND, REPLACEMENT)
        whenever(repo.listPaymentsOrNull()).thenReturn(listOf(read, unread))
        val sut = rails(repo, service = transactions(TXID to listOf(output(SCRIPT, 400L))))

        assertEquals(7_000L, sut.receivedOnchain(SCRIPT, 400uL)?.confirmedAtMs)
        assertFailsWith<PaykitRailUnavailable> { sut.receivedOnchain(SCRIPT, 401uL) }
    }

    @Test
    fun `a savings send stopped before a transaction was signed sent nothing`() = runTest {
        val repo = mock<LightningRepo>()
        val sut = rails(repo, store = sendsStore(SAVINGS_SEND))

        whenever(repo.currentOnchainSendAttempt()).thenReturn(null)
        assertEquals(PaykitRailOnchainStatus.NeverSent, sut.onchainSend(ATTEMPT))
        whenever(repo.currentOnchainSendAttempt())
            .thenReturn(attempt(txid = REPLACEMENT, candidates = listOf(REPLACEMENT)).copy(address = "bcrt1qother"))
        assertEquals(PaykitRailOnchainStatus.NeverSent, sut.onchainSend(ATTEMPT))

        // Unless the wallet's own guard can't tell, or holds a send to the same address.
        whenever(repo.currentOnchainSendAttempt()).thenReturn(attempt(txid = null, candidates = emptyList()))
        assertEquals(PaykitRailOnchainStatus.Pending, sut.onchainSend(ATTEMPT))
        whenever(repo.currentOnchainSendAttempt()).thenAnswer { throw IllegalStateException("unreadable") }
        assertEquals(PaykitRailOnchainStatus.Pending, sut.onchainSend(ATTEMPT))
    }

    @Test
    fun `a hardware payment stopped before its transaction was handed over sent nothing`() = runTest {
        val send = SAVINGS_SEND.copy(route = PaykitRailOnchainSend.Route.SIGNED)

        assertEquals(PaykitRailOnchainStatus.NeverSent, rails(mock(), store = sendsStore(send)).onchainSend(ATTEMPT))
    }

    @Test
    fun `a savings send whose transaction was signed stays pending until the wallet knows how it ended`() = runTest {
        val repo = mock<LightningRepo>()
        whenever(repo.currentOnchainSendAttempt()).thenReturn(null)

        // Broadcast with its txid noted, and still unconfirmed.
        whenever(repo.listPaymentsOrNull()).thenReturn(listOf(payment(ConfirmationStatus.Unconfirmed)))
        val broadcast = rails(repo, store = sendsStore(SAVINGS_SEND.copy(candidateTxid = TXID)))
        assertEquals(PaykitRailOnchainStatus.Pending, broadcast.onchainSend(ATTEMPT))

        // Its txid noted, and the wallet knows no payment of it: still pending, never failed.
        whenever(repo.currentOnchainSendAttempt()).thenReturn(null)
        whenever(repo.listPaymentsOrNull()).thenReturn(emptyList())
        assertEquals(PaykitRailOnchainStatus.Pending, broadcast.onchainSend(ATTEMPT))
    }

    @Test
    fun `a savings send spends only the coins the user picked and carries its tags`() = runTest {
        val repo = mock<LightningRepo>()
        stubSendOnChain(repo)
        val savings = PaykitSavingsChoice(coins = listOf(COIN), tags = listOf("lunch"))

        rails(repo, store = sendsStore())
            .sendOnchain(ADDRESS, 1_000uL, 1u, false, null, ATTEMPT, "", savings) {}

        verifySendOnChain(repo, listOf(SpendableUtxo(OutPoint(HASH, 1u), 0uL)), isMaxAmount = false, listOf("lunch"))
    }

    @Test
    fun `the wallet and its activity catch up after a savings send that went out`() = runTest {
        val repo = mock<LightningRepo>()
        val activity = mock<ActivityRepo>()
        whenever(repo.sync()).thenReturn(Result.success(LightningRepo.SyncRun.Synced))
        whenever(activity.syncActivities()).thenReturn(Result.success(Unit))
        val sut = rails(repo, store = sendsStore(), activity = activity)

        stubSendOnChain(repo, Result.success(OnchainSendOutcome.Unknown(TXID)))
        assertFailsWith<PaykitRailInDoubt> { sut.sendOnchain(ADDRESS, 1_000uL, 1u, false, null, "doubt", "") {} }
        verifyBlocking(repo, never()) { sync() }

        stubSendOnChain(repo)
        sut.sendOnchain(ADDRESS, 1_000uL, 1u, false, null, ATTEMPT, "") {}
        verifyBlocking(repo) { sync() }
        verifyBlocking(activity) { syncActivities() }
    }

    @Test
    fun `a send of everything sweeps the wallet only while every coin was picked`() = runTest {
        val repo = mock<LightningRepo>()
        stubSendOnChain(repo)
        val sut = rails(repo, store = sendsStore())
        val picked = listOf(SpendableUtxo(OutPoint(HASH, 1u), 0uL))
        val received = SpendableUtxo(OutPoint(TXID, 0u), 700uL)
        val savings = PaykitSavingsChoice(coins = listOf(COIN), sendMax = true)

        whenever(repo.listSpendableOutputs())
            .thenReturn(Result.success(listOf(SpendableUtxo(OutPoint(HASH, 1u), 9_000uL), received)))
        sut.sendOnchain(ADDRESS, 1_000uL, 1u, false, null, ATTEMPT, "", savings) {}
        verifySendOnChain(repo, picked, isMaxAmount = false)

        whenever(repo.listSpendableOutputs())
            .thenReturn(Result.success(listOf(SpendableUtxo(OutPoint(HASH, 1u), 9_000uL))))
        sut.sendOnchain(ADDRESS, 1_000uL, 1u, false, null, ATTEMPT, "", savings) {}
        verifySendOnChain(repo, picked, isMaxAmount = true)

        sut.sendOnchain(ADDRESS, 1_000uL, 1u, false, null, ATTEMPT, "", PaykitSavingsChoice(sendMax = true)) {}
        verifySendOnChain(repo, null, isMaxAmount = true)
    }

    @Test
    fun `a signed transaction is broadcast as it is, and only when it pays the address the exact amount`() = runTest {
        val trezor = broadcaster(Result.success(SIGNED.txid))
        val sut = rails(mock(), store = sendsStore(), trezor = trezor)

        assertFailsWith<PaykitRailNotSent> { sut.sendSigned(ADDRESS, 999uL, SIGNED, ATTEMPT) }
        assertFailsWith<PaykitRailNotSent> { sut.sendSigned(ADDRESS, 1_000uL, SIGNED.copy(txid = TXID), ATTEMPT) }
        verifyBlocking(trezor, never()) { broadcastRawTxAtBoundary(any(), anyOrNull(), any()) }

        assertEquals(SIGNED.txid, sut.sendSigned(ADDRESS, 1_000uL, SIGNED, ATTEMPT))
        verifyBlocking(trezor) { broadcastRawTxAtBoundary(eq(SIGNED.bytes), anyOrNull(), any()) }
        assertEquals(PaykitRailOnchainStatus.Sent(SIGNED.txid), sut.onchainSend(ATTEMPT))
    }

    @Test
    fun `a signed transaction no server got was never sent`() = runTest {
        val unreached = BroadcastException.ElectrumException("Failed to connect to Electrum: refused")
        val sut = rails(mock(), store = sendsStore(), trezor = broadcaster(Result.failure(unreached)))

        assertFailsWith<PaykitRailNotSent> { sut.sendSigned(ADDRESS, 1_000uL, SIGNED, ATTEMPT) }

        assertEquals(PaykitRailOnchainStatus.NeverSent, sut.onchainSend(ATTEMPT))
    }

    @Test
    fun `a signed transaction in doubt stays pending until the chain shows it`() = runTest {
        val unanswered = BroadcastException.ElectrumException("broadcast failed: connection lost")
        val onchain = mock<OnchainService>()
        val chain = mock<SparkPayoutChain>()
        val sut = rails(
            mock(),
            store = sendsStore(),
            trezor = broadcaster(Result.failure(unanswered)),
            onchain = onchain,
            chain = chain,
        )
        whenever(onchain.unspentOutputs(any(), any(), anyOrNull())).thenThrow(IllegalStateException("offline"))

        assertFailsWith<PaykitRailInDoubt> { sut.sendSigned(ADDRESS, 1_000uL, SIGNED, ATTEMPT) }
        assertEquals(PaykitRailOnchainStatus.Pending, sut.onchainSend(ATTEMPT))

        whenever(chain.isMined(SIGNED.txid)).thenReturn(true)
        assertEquals(PaykitRailOnchainStatus.Sent(SIGNED.txid), sut.onchainSend(ATTEMPT))
    }

    @Test
    fun `only the chain shows what became of a signed transaction`() = runTest {
        val chain = mock<SparkPayoutChain>()
        val sut = rails(mock(), store = sendsStore(), chain = chain)
        val coin = OnchainSendInput("11".repeat(32), 0u)
        assertEquals(listOf(coin), SIGNED.inputs())

        // No server knows it, or none answers.
        assertEquals(PaykitRailOnchainStatus.Pending, sut.signedSend(ADDRESS, SIGNED))

        whenever(chain.confirmedSpender(coin.txid, coin.vout, SIGNED.txid)).thenReturn(SIGNED.txid)
        assertEquals(PaykitRailOnchainStatus.Sent(SIGNED.txid), sut.signedSend(ADDRESS, SIGNED))

        whenever(chain.confirmedSpender(coin.txid, coin.vout, SIGNED.txid)).thenReturn(TXID)
        assertEquals(PaykitRailOnchainStatus.Failed, sut.signedSend(ADDRESS, SIGNED))

        whenever(chain.isMined(SIGNED.txid)).thenReturn(true)
        assertEquals(PaykitRailOnchainStatus.Sent(SIGNED.txid), sut.signedSend(ADDRESS, SIGNED))
    }

    @Test
    fun `a signed transaction that may be out from before stays pending however its broadcast stops`() = runTest {
        val unreached = BroadcastException.ElectrumException("Failed to connect to Electrum: refused")
        val signed = SIGNED.copy(mayBeOut = true)
        val trezor = mock<TrezorRepo>()
        whenever(trezor.broadcastRawTxAtBoundary(any(), anyOrNull(), any())).doSuspendableAnswer {
            runCatching {
                it.getArgument<suspend () -> Unit>(2)()
                throw unreached
            }
        }
        val sut = rails(mock(), store = sendsStore(), trezor = trezor)

        assertFailsWith<PaykitRailInDoubt> { sut.sendSigned(ADDRESS, 1_000uL, signed, "unreached") }
        assertFailsWith<PaykitRailInDoubt> {
            sut.sendSigned(ADDRESS, 1_000uL, signed, "stopped") { throw PaykitRailNotSent("request ended") }
        }

        assertEquals(PaykitRailOnchainStatus.Pending, sut.onchainSend("unreached"))
        assertEquals(PaykitRailOnchainStatus.NeverSent, sut.onchainSend("stopped"), "Not by this send")
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `a mined signed transaction went out though the electrum server never answers`() = runTest {
        val asked = CompletableDeferred<Unit>()
        val answer = CompletableDeferred<List<AccountUtxo>>()
        val onchain = mock<OnchainService> {
            onBlocking { unspentOutputs(eq(ADDRESS), any(), anyOrNull()) } doSuspendableAnswer {
                ServiceQueue.CORE.background {
                    asked.complete(Unit)
                    answer.await()
                }
            }
        }
        val chain = mock<SparkPayoutChain> { onBlocking { isMined(SIGNED.txid) } doReturn true }
        val trezor = broadcaster(Result.failure(BroadcastException.ElectrumException("connection lost")))
        val sut = rails(mock(), store = sendsStore(), trezor = trezor, onchain = onchain, chain = chain)
        assertFailsWith<PaykitRailInDoubt> { sut.sendSigned(ADDRESS, 1_000uL, SIGNED, ATTEMPT) }

        val status = async { sut.onchainSend(ATTEMPT) }
        asked.await()
        advanceTimeBy(11.seconds)
        val hasEnded = status.isCompleted
        answer.complete(emptyList())

        assertTrue(hasEnded, "Still waiting for the server")
        assertEquals(PaykitRailOnchainStatus.Sent(SIGNED.txid), status.await())
    }

    @Test
    fun `an unspent output of a signed transaction at the payee's address shows it went out`() = runTest {
        val unanswered = BroadcastException.ElectrumException("broadcast failed: connection lost")
        val onchain = mock<OnchainService>()
        val output = mock<AccountUtxo> { on { txid } doReturn SIGNED.txid }
        whenever(onchain.unspentOutputs(eq(ADDRESS), any(), anyOrNull())).thenReturn(listOf(output))
        val trezor = broadcaster(Result.failure(unanswered))
        val sut = rails(mock(), store = sendsStore(), trezor = trezor, onchain = onchain)

        assertFailsWith<PaykitRailInDoubt> { sut.sendSigned(ADDRESS, 1_000uL, SIGNED, ATTEMPT) }

        assertEquals(PaykitRailOnchainStatus.Sent(SIGNED.txid), sut.onchainSend(ATTEMPT))
    }

    @Test
    fun `a signed transaction that paid for one attempt doesn't pay for another made with it`() = runTest {
        val onchain = mock<OnchainService>()
        val output = mock<AccountUtxo> { on { txid } doReturn SIGNED.txid }
        whenever(onchain.unspentOutputs(eq(ADDRESS), any(), anyOrNull())).thenReturn(listOf(output))
        val trezor = broadcaster(Result.failure(BroadcastException.ElectrumException("connection lost")))
        val sut = rails(mock(), store = sendsStore(), trezor = trezor, onchain = onchain)
        assertFailsWith<PaykitRailInDoubt> { sut.sendSigned(ADDRESS, 1_000uL, SIGNED, ATTEMPT) }
        stubBroadcast(trezor, Result.success(SIGNED.txid))
        assertEquals(SIGNED.txid, sut.sendSigned(ADDRESS, 1_000uL, SIGNED, "another"))

        assertEquals(PaykitRailOnchainStatus.Sent(SIGNED.txid), sut.onchainSend("another"))
        assertEquals(PaykitRailOnchainStatus.Failed, sut.onchainSend(ATTEMPT))
    }

    @Test
    fun `a signed transaction found paid for one attempt while another broadcasts it pays only the first`() = runTest {
        val onchain = mock<OnchainService>()
        val output = mock<AccountUtxo> { on { txid } doReturn SIGNED.txid }
        whenever(onchain.unspentOutputs(eq(ADDRESS), any(), anyOrNull())).thenReturn(listOf(output))
        val trezor = broadcaster(Result.failure(BroadcastException.ElectrumException("connection lost")))
        val sut = rails(mock(), store = sendsStore(), trezor = trezor, onchain = onchain)
        assertFailsWith<PaykitRailInDoubt> { sut.sendSigned(ADDRESS, 1_000uL, SIGNED, ATTEMPT) }
        whenever(trezor.broadcastRawTxAtBoundary(any(), anyOrNull(), any())).doSuspendableAnswer {
            it.getArgument<suspend () -> Unit>(2)()
            assertEquals(PaykitRailOnchainStatus.Sent(SIGNED.txid), sut.onchainSend(ATTEMPT))
            Result.success(SIGNED.txid)
        }

        assertFailsWith<PaykitRailInDoubt> { sut.sendSigned(ADDRESS, 1_000uL, SIGNED, "another") }

        assertEquals(PaykitRailOnchainStatus.Sent(SIGNED.txid), sut.onchainSend(ATTEMPT))
        assertEquals(PaykitRailOnchainStatus.Failed, sut.onchainSend("another"))
    }

    @Test
    fun `an attempt broadcasts the same signed transaction again but never another one`() = runTest {
        val unanswered = BroadcastException.ElectrumException("broadcast failed: connection lost")
        val unreached = BroadcastException.ElectrumException("Failed to connect to Electrum: refused")
        val trezor = broadcaster(Result.failure(unanswered))
        val sut = rails(mock(), store = sendsStore(), trezor = trezor)
        assertFailsWith<PaykitRailInDoubt> { sut.sendSigned(ADDRESS, 1_000uL, SIGNED, ATTEMPT) }

        val other = signedTransaction(SCRIPT to 1_000uL)
        assertFailsWith<PaykitRailInDoubt> { sut.sendSigned(ADDRESS, 1_000uL, other, ATTEMPT) }
        verifyBlocking(trezor, never()) { broadcastRawTxAtBoundary(eq(other.bytes), anyOrNull(), any()) }

        // The first broadcast may have gone out, so one that reached no server proves nothing.
        stubBroadcast(trezor, Result.failure(unreached))
        assertFailsWith<PaykitRailInDoubt> { sut.sendSigned(ADDRESS, 1_000uL, SIGNED, ATTEMPT) }
        assertEquals(PaykitRailOnchainStatus.Pending, sut.onchainSend(ATTEMPT))
        verifyBlocking(trezor, times(2)) { broadcastRawTxAtBoundary(eq(SIGNED.bytes), anyOrNull(), any()) }
    }

    @Test
    fun `a signed transaction the server refuses at its first broadcast was never sent`() = runTest {
        for (reason in listOf("min relay fee not met, 100 < 110", "mempool min fee not met, 110 < 300", "non-final")) {
            val sut = rails(mock(), store = sendsStore(), trezor = broadcaster(refusal(reason)))

            assertFailsWith<PaykitRailNotSent>(reason) { sut.sendSigned(ADDRESS, 1_000uL, SIGNED, ATTEMPT) }

            assertEquals(PaykitRailOnchainStatus.NeverSent, sut.onchainSend(ATTEMPT), reason)
        }
    }

    @Test
    fun `an answer that doesn't show a signed transaction isn't out leaves it pending`() = runTest {
        val replaced = "insufficient fee, rejecting replacement ${"ab".repeat(32)}; " +
            "new feerate 0.00001000 BTC/kvB <= old feerate 0.00001018 BTC/kvB"
        val answers = listOf(
            refusal("bad-txns-inputs-missingorspent"),
            refusal("txn-mempool-conflict"),
            refusal(replaced),
            refusal("unknown"),
            // Not the server's answer to this broadcast.
            Result.failure(BroadcastException.ElectrumException("Broadcast failed: min relay fee not met")),
        )
        for (answer in answers) {
            val sut = rails(mock(), store = sendsStore(), trezor = broadcaster(answer))

            assertFailsWith<PaykitRailInDoubt>("$answer") { sut.sendSigned(ADDRESS, 1_000uL, SIGNED, ATTEMPT) }

            assertEquals(PaykitRailOnchainStatus.Pending, sut.onchainSend(ATTEMPT), "$answer")
        }
    }

    @Test
    fun `a refusal of a signed transaction that may be out already leaves it pending`() = runTest {
        val unanswered = BroadcastException.ElectrumException("Broadcast failed: connection lost")
        val trezor = broadcaster(Result.failure(unanswered))
        val sut = rails(mock(), store = sendsStore(), trezor = trezor)
        assertFailsWith<PaykitRailInDoubt> { sut.sendSigned(ADDRESS, 1_000uL, SIGNED, ATTEMPT) }
        stubBroadcast(trezor, refusal())

        // The same payment, another one with the same transaction, and one sent before outside Paykit.
        assertFailsWith<PaykitRailInDoubt> { sut.sendSigned(ADDRESS, 1_000uL, SIGNED, ATTEMPT) }
        assertFailsWith<PaykitRailInDoubt> { sut.sendSigned(ADDRESS, 1_000uL, SIGNED, "another") }
        val other = signedTransaction(SCRIPT to 1_000uL).copy(mayBeOut = true)
        assertFailsWith<PaykitRailInDoubt> { sut.sendSigned(ADDRESS, 1_000uL, other, "outside") }

        for (attemptId in listOf(ATTEMPT, "another", "outside")) {
            assertEquals(PaykitRailOnchainStatus.Pending, sut.onchainSend(attemptId), attemptId)
        }
    }

    @Test
    fun `a refused signed transaction can be paid again with the same bytes`() = runTest {
        val unanswered = BroadcastException.ElectrumException("Broadcast failed: connection lost")
        val cases = listOf(
            refusal() to PaykitRailOnchainStatus.NeverSent,
            Result.success(SIGNED.txid) to PaykitRailOnchainStatus.Sent(SIGNED.txid),
            Result.failure<String>(unanswered) to PaykitRailOnchainStatus.Pending,
        )
        for ((answer, expected) in cases) {
            val trezor = broadcaster(refusal())
            val sut = rails(mock(), store = sendsStore(), trezor = trezor)
            assertFailsWith<PaykitRailNotSent> { sut.sendSigned(ADDRESS, 1_000uL, SIGNED, ATTEMPT) }

            stubBroadcast(trezor, answer)
            runCatching { sut.sendSigned(ADDRESS, 1_000uL, SIGNED, "again") }

            assertEquals(expected, sut.onchainSend("again"))
            assertEquals(PaykitRailOnchainStatus.NeverSent, sut.onchainSend(ATTEMPT))
            assertNull(sut.onchainRecord(ATTEMPT)?.candidateTxid, "The first payment keeps the second one's txid")
        }
    }

    @Test
    fun `a refusal that can't be saved leaves a signed transaction pending`() = runTest {
        val store = sendsStore()
        val trezor = mock<TrezorRepo>()
        whenever(trezor.broadcastRawTxAtBoundary(any(), anyOrNull(), any())).doSuspendableAnswer {
            it.getArgument<suspend () -> Unit>(2)()
            whenever(store.writeFile(any())).thenAnswer { throw IOException("disk full") }
            refusal()
        }
        val sut = rails(mock(), store = store, trezor = trezor)

        assertFailsWith<PaykitRailInDoubt> { sut.sendSigned(ADDRESS, 1_000uL, SIGNED, ATTEMPT) }

        assertEquals(PaykitRailOnchainStatus.Pending, sut.onchainSend(ATTEMPT))
    }

    @Test
    fun `an attempt without a send record is told as such, and only a refusal mark makes it never sent`() = runTest {
        assertEquals(PaykitRailOnchainStatus.NoRecord, rails(mock(), store = sendsStore()).onchainSend(ATTEMPT))

        val refused = rails(mock(), store = sendsStore(SAVINGS_SEND.copy(notSent = true)))
        assertEquals(PaykitRailOnchainStatus.NeverSent, refused.onchainSend(ATTEMPT))
    }

    @Test
    fun `a savings send refused right before it leaves keeps no transaction and says why`() = runTest {
        val refusal = PaykitRailNotSent("request ended", PaykitPaymentFailure.REQUEST_EXPIRED)
        val repo = mock<LightningRepo>()
        stubPreparedSend(repo) {
            val stopped = assertFailsWith<PaykitRailNotSent> {
                it.getArgument<suspend () -> Unit>(ON_PREPARED - 1)()
            }
            Result.failure(OnchainSendNotDispatchedError(stopped))
        }
        val sut = rails(repo, store = sendsStore())

        val error = assertFailsWith<PaykitRailNotSent> {
            sut.sendOnchain(ADDRESS, 1_000uL, 1u, false, null, ATTEMPT, "", beforeSubmit = { throw refusal }) {}
        }

        assertEquals(PaykitPaymentFailure.REQUEST_EXPIRED, error.failure)
        assertEquals(PaykitRailOnchainStatus.NeverSent, sut.onchainSend(ATTEMPT))
    }

    @Test
    fun `a savings send that fails in an unknown way once its transaction was made stays pending`() = runTest {
        for (isPrepared in listOf(false, true)) {
            val repo = mock<LightningRepo>()
            stubPreparedSend(repo) {
                if (isPrepared) it.getArgument<suspend (String) -> Unit>(ON_PREPARED)(TXID)
                Result.failure(AppError("unknown"))
            }
            whenever(repo.currentOnchainSendAttempt()).thenReturn(null)
            whenever(repo.listPaymentsOrNull()).thenReturn(emptyList())
            val sut = rails(repo, store = sendsStore())

            val error = assertFails {
                sut.sendOnchain(ADDRESS, 1_000uL, 1u, false, null, ATTEMPT, "") {}
            }

            val expected = if (isPrepared) PaykitRailOnchainStatus.Pending else PaykitRailOnchainStatus.NeverSent
            assertEquals(!isPrepared, error is PaykitRailNotSent, "$error")
            assertEquals(expected, sut.onchainSend(ATTEMPT))
        }
    }

    @Test
    fun `a signed transaction refused right before it goes out isn't broadcast`() = runTest {
        val refusal = PaykitRailNotSent("request ended", PaykitPaymentFailure.REQUEST_EXPIRED)
        val trezor = mock<TrezorRepo>()
        whenever(trezor.broadcastRawTxAtBoundary(any(), anyOrNull(), any())).doSuspendableAnswer {
            Result.failure(assertFailsWith<PaykitRailNotSent> { it.getArgument<suspend () -> Unit>(2)() })
        }
        val sut = rails(mock(), store = sendsStore(), trezor = trezor)

        val error = assertFailsWith<PaykitRailNotSent> {
            sut.sendSigned(ADDRESS, 1_000uL, SIGNED, ATTEMPT) { throw refusal }
        }

        assertEquals(PaykitPaymentFailure.REQUEST_EXPIRED, error.failure)
        assertEquals(PaykitRailOnchainStatus.NeverSent, sut.onchainSend(ATTEMPT))
    }

    @Test
    fun `a savings send that stops once out is found by the txid saved before it went out`() = runTest {
        val repo = mock<LightningRepo>()
        val broadcast = CompletableDeferred<Unit>()
        whenever(
            repo.sendOnChain(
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
        ).doSuspendableAnswer {
            it.getArgument<suspend (String) -> Unit>(ON_PREPARED)(TXID)
            broadcast.complete(Unit)
            awaitCancellation()
        }
        val sut = rails(repo, store = sendsStore())
        val send = launch {
            sut.sendOnchain(SAVINGS_SEND.address, SAVINGS_SEND.sats, 1u, false, null, ATTEMPT, "", onTxid = {})
        }
        broadcast.await()
        send.cancelAndJoin()
        whenever(repo.currentOnchainSendAttempt()).thenReturn(null)
        whenever(repo.listPaymentsOrNull())
            .thenReturn(listOf(payment(ConfirmationStatus.Confirmed("00".repeat(32), height = 1u, timestamp = 1uL))))

        assertEquals(PaykitRailOnchainStatus.Sent(TXID), sut.onchainSend(ATTEMPT))
    }

    @Test
    fun `an on-chain send doesn't start from any balance once its wallet closed`() = runTest {
        val spark = mock<SparkRepo>()
        whenever(spark.canWithdraw(any())).thenReturn(true)
        whenever(spark.withdrawalTxidsTo(ADDRESS)).thenReturn(emptySet())
        val store = sendsStore()
        val sut = rails(mock(), spark = spark, store = store)

        for (viaSpending in listOf(true, false)) {
            assertFailsWith<PaykitRailNotSent>("$viaSpending") {
                sut.sendOnchain(ADDRESS, 1_000uL, 1u, viaSpending, null, ATTEMPT, "", isWalletOpen = { false }) {}
            }
        }
        assertFailsWith<PaykitRailNotSent> {
            sut.sendSigned(ADDRESS, 1_000uL, SIGNED, ATTEMPT, isWalletOpen = { false })
        }

        assertEquals("{}", store.file("").readText())
    }

    @Test
    fun `an on-chain payment whose wallet closes on the way ends unpaid once that wallet opens again`() = runTest {
        val outcomes = mutableMapOf<String, MethodOutcome?>()
        for (step in OnchainStep.entries) {
            for ((route, plan) in onchainPlans()) {
                val payment = OnchainPayment(plan)
                payment.onStep = { if (it == step) payment.closeWallet() }

                assertFailsWith<MethodException>("$route $step") { payment.pay() }
                assertEquals(0, payment.sends, "$route $step")
                payment.reopenWallet()
                outcomes["$route $step"] = payment.outcome()
            }
        }

        assertEquals<Map<String, MethodOutcome?>>(outcomes.mapValues { MethodOutcome.Failed }, outcomes)
    }

    @Test
    fun `an on-chain payment the app dies in before it goes out ends unpaid at the next start`() = runTest {
        val outcomes = mutableMapOf<String, MethodOutcome?>()
        for (step in OnchainStep.entries) {
            for ((route, plan) in onchainPlans()) {
                val payment = OnchainPayment(plan)
                var left: Pair<String, String>? = null
                payment.onStep = { if (it == step) left = payment.files() }

                payment.pay()
                payment.restart(checkNotNull(left))
                outcomes["$route $step"] = payment.outcome()
            }
        }

        assertEquals<Map<String, MethodOutcome?>>(outcomes.mapValues { MethodOutcome.Failed }, outcomes)
    }

    @Test
    fun `an on-chain payment is the only one its plan pays`() = runTest {
        for ((route, plan) in onchainPlans()) {
            val payment = OnchainPayment(plan)

            assertFailsWith<MethodException.NotSubmitted>("$route") { payment.pay(ATTEMPT, "another") }

            // The commit of a swap moves no money yet.
            val sends = if (route == PaykitRailOnchainSend.Route.SWAP) 0 else 1
            assertEquals(sends, payment.sends, "$route")
        }
    }

    @Test
    fun `of two payments that read the same plan at once only one goes out`() = runTest {
        for ((route, plan) in onchainPlans()) {
            val payment = OnchainPayment(plan)

            val ended = payment.payAtOnce(ATTEMPT, "another")

            val refused = ended.mapNotNull { it.exceptionOrNull() }
            assertIs<MethodException.NotSubmitted>(refused.singleOrNull(), "$route")
            val sends = if (route == PaykitRailOnchainSend.Route.SWAP) 0 else 1
            assertEquals(sends, payment.sends, "$route")
        }
    }

    @Test
    fun `an on-chain payment counts as sent before anything of it is handed over`() = runTest {
        for ((route, plan) in onchainPlans()) {
            val payment = OnchainPayment(plan)
            var isUnsent: Boolean? = null
            payment.onStep = { if (it == OnchainStep.HANDED_OVER) isUnsent = payment.isUnsent() }

            payment.pay()

            assertEquals(false, isUnsent, "$route")
        }
    }

    @Test
    fun `a savings send in doubt that outlasts its wallet leaves nothing in the next one's file`() = runTest {
        val store = sendsStore()
        val sends = store.file("")
        for (result in listOf(
            Result.success(OnchainSendOutcome.Unknown(TXID)),
            Result.failure<OnchainSendOutcome>(OnchainSendPendingError(AppError("connection lost"), TXID)),
        )) {
            val repo = mock<LightningRepo>()
            stubPreparedSend(repo) {
                it.getArgument<suspend (String) -> Unit>(ON_PREPARED)(TXID)
                assertTrue(TXID in sends.readText())
                sends.writeText("{}")
                result
            }

            assertFailsWith<PaykitRailInDoubt> {
                rails(repo, store = store).sendOnchain(ADDRESS, 1_000uL, 1u, false, null, ATTEMPT, "") {}
            }

            assertEquals("{}", sends.readText(), "$result")
        }
    }

    @Test
    fun `a savings send is held to the reviewed fee, so a higher prepared fee sends nothing`() = runTest {
        val repo = mock<LightningRepo>()
        val prepared = CompletableDeferred<Unit>()
        whenever(
            repo.sendOnChain(
                any(), any(), anyOrNull(), anyOrNull(), anyOrNull(), any(), anyOrNull(),
                any(), any(), any(), any(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull(),
                paymentDeadlineAt = anyOrNull(),
                contactPublicKey = anyOrNull(),
                approvedMiningFeeSats = eq(1_484uL),
                reviewHigherFee = anyOrNull(),
                recheckBeforeSubmission = any(),
                onPrepared = any(),
                paykitAttemptId = anyOrNull(),
            ),
        ).doSuspendableAnswer {
            prepared.complete(Unit)
            awaitCancellation()
        }
        val sut = rails(repo, store = sendsStore())
        val send = launch {
            sut.sendOnchain(SAVINGS_SEND.address, SAVINGS_SEND.sats, 7u, false, 1_484uL, ATTEMPT, "", onTxid = {})
        }

        prepared.await()
        send.cancelAndJoin()
    }

    private fun openRequest() = PaykitIncomingRequest(
        id = RequestId(ByteArray(32), ByteArray(32)),
        payee = "pubky",
        amount = PaykitBitcoin.amount(1_000uL),
        note = "",
        createdAtMs = 0L,
        expiresAtMs = null,
        status = PaykitIncomingRequest.Status.BEING_PAID,
        manualOnly = false,
    )

    private fun journalOf(request: PaykitIncomingRequest) = journalOf(
        PaykitMethodAttempt(
            attemptId = ATTEMPT,
            endpoint = PaykitBitcoin.onchainIdentifiers(Env.network).first(),
            payload = ADDRESS,
            amountValue = request.amount.value,
            rail = PaykitMethodAttempt.Rail.ONCHAIN,
            createdAtMs = 0L,
            paysFor = request.key,
        ),
    )

    private fun lightningJournal(
        createdAtMs: Long,
        lightningRail: LightningRail,
        earlierNodeRecordMs: Long? = null,
    ) = journalOf(
        PaykitMethodAttempt(
            attemptId = ATTEMPT,
            endpoint = PaykitBitcoin.LIGHTNING_BOLT11,
            payload = "bolt11",
            amountValue = "0.00001",
            rail = PaykitMethodAttempt.Rail.LIGHTNING,
            createdAtMs = createdAtMs,
            paymentHash = HASH,
            lightningRail = lightningRail,
            earlierNodeRecordMs = earlierNodeRecordMs,
        ),
    )

    private fun journalOf(attempt: PaykitMethodAttempt): PaykitMethodJournal {
        val file = File.createTempFile("method-journal", ".json").apply {
            delete()
            deleteOnExit()
        }
        val attempts = PaykitJsonFile(file, ListSerializer(PaykitMethodAttempt.serializer())) { emptyList() }
        return PaykitMethodJournal(attempts).also { it.begin(attempt) }
    }

    private fun sendsStore(vararg sends: PaykitRailOnchainSend): PaykitWalletStore {
        val sendsFile = File.createTempFile("onchain-sends", ".json").apply { deleteOnExit() }
        PaykitJsonFile(sendsFile, MapSerializer(String.serializer(), PaykitRailOnchainSend.serializer())) { emptyMap() }
            .save(sends.associateBy { ATTEMPT })
        return mock {
            on { file(any()) } doReturn sendsFile
            on { writeFile(any()) } doAnswer { it.getArgument<() -> Unit>(0)() }
            on { withFiles<Any?>(any()) } doAnswer { it.getArgument<() -> Any?>(0)() }
        }
    }

    /** A payment for each way an on-chain send goes out. */
    private fun onchainPlans(): Map<PaykitRailOnchainSend.Route, PaykitPaymentPlan> {
        val plan = PaykitPaymentPlan(
            rail = PaykitMethodAttempt.Rail.ONCHAIN,
            amountSats = 1_000uL,
            payee = PubkyPublicKeyFormat.fromBytes(ByteArray(32)),
            destination = PaykitDestination(
                appId = "app",
                endpoint = checkNotNull(PaykitBitcoin.onchainIdentifier(ADDRESS)),
                payload = ADDRESS,
                payloadHash = "hash",
                amount = PaykitBitcoin.amount(1_000uL),
            ),
        )
        val spending = plan.copy(viaSpending = true, spendingFeeCapSats = 10_000uL)
        return mapOf(
            PaykitRailOnchainSend.Route.SAVINGS to plan.copy(satsPerVbyte = 1u),
            PaykitRailOnchainSend.Route.SPARK to spending,
            PaykitRailOnchainSend.Route.SWAP to spending.copy(swapProvider = "provider"),
            PaykitRailOnchainSend.Route.SIGNED to plan.copy(signedTransaction = SIGNED),
        )
    }

    /** What an on-chain send goes through, up to the wallet, Spark, a swap provider or the hardware wallet's server. */
    private enum class OnchainStep { BEFORE_RECORD, ON_RECORD, HANDED_OVER }

    /**
     * An on-chain payment as [plan] says, over the real rails and journal. The wallet's files stay as it closes, and
     * its journal can't be written until it opens again.
     */
    private inner class OnchainPayment(private val plan: PaykitPaymentPlan) {
        /** Runs the first time the send gets to a step. */
        var onStep: (OnchainStep) -> Unit = {}

        /** How often money left. */
        var sends = 0
            private set

        private val steps = mutableSetOf<OnchainStep>()
        private var isOpen = true
        private var closes = 0
        private val journalFile = File.createTempFile("method-journal", ".json").apply {
            writeText("[]")
            deleteOnExit()
        }
        private val sendsFile = File.createTempFile("onchain-sends", ".json").apply {
            writeText(NO_SENDS)
            deleteOnExit()
        }
        private val store = mock<PaykitWalletStore> {
            on { file(any()) } doReturn sendsFile
            on { writeFile(any()) } doAnswer { it.getArgument<() -> Unit>(0)() }
            on { withFiles<Any?>(any()) } doAnswer { call ->
                if (!isOnRecord()) reach(OnchainStep.BEFORE_RECORD)
                call.getArgument<() -> Any?>(0)().also { if (isOnRecord()) reach(OnchainStep.ON_RECORD) }
            }
        }
        private val repo = runningNode()
        private val spark = mock<SparkRepo> { on { state } doReturn MutableStateFlow(SparkState()) }
        private val swaps = mock<PubkySwapsRouteRepo>()
        private val trezor = mock<TrezorRepo>()
        private val stage = PaykitPaymentPlanStage()
        private val rails: PaykitLivePaymentRails = rails(
            repo = repo,
            spark = spark,
            store = store,
            wallet = mock {
                on { balanceState } doReturn MutableStateFlow(BalanceState())
                on { refreshMaxSendLightning() } doReturn BalanceState()
            },
            trezor = trezor,
            swaps = swaps,
            stage = stage,
        )
        private var journal: PaykitMethodJournal = journal()

        /** Has the method make each of [attemptIds] in turn while the plan's one payment runs. */
        suspend fun pay(vararg attemptIds: String = arrayOf(ATTEMPT)): MethodOutcome {
            stubRails()
            return stage.plans.during(plan) { attemptIds.map { method().pay(payment(it)) }.last() }
        }

        /** Has the method make both of [attemptIds] while the plan's one payment runs, once each has read the plan. */
        suspend fun payAtOnce(vararg attemptIds: String): List<Result<MethodOutcome>> {
            stubRails()
            val haveRead = CyclicBarrier(attemptIds.size)
            val rails = object : PaykitPaymentRails by rails {
                override fun stagedPlan() = rails.stagedPlan().also { haveRead.await(5, TimeUnit.SECONDS) }
            }
            return stage.plans.during(plan) {
                withContext(Dispatchers.IO) {
                    attemptIds.map { async { runCatching { method(rails).pay(payment(it)) } } }.awaitAll()
                }
            }
        }

        private fun payment(attemptId: String) = MethodPayment(
            ByteArray(32),
            ByteArray(32),
            checkNotNull(PaykitBitcoin.onchainIdentifier(ADDRESS)),
            ADDRESS,
            PaykitBitcoin.amount(1_000uL),
            attemptId,
            null,
            userStarted = true,
        )

        suspend fun outcome(): MethodOutcome? = method().payment(ATTEMPT)

        fun isUnsent(): Boolean? = journal.attempt(ATTEMPT)?.isUnsent

        fun closeWallet() {
            closes++
            isOpen = false
        }

        fun reopenWallet() {
            isOpen = true
        }

        fun files(): Pair<String, String> = journalFile.readText() to sendsFile.readText()

        fun restart(files: Pair<String, String>) {
            journalFile.writeText(files.first)
            sendsFile.writeText(files.second)
            journal = journal()
        }

        private fun isOnRecord() = sendsFile.readText() != NO_SENDS

        private fun reach(step: OnchainStep) {
            if (steps.add(step)) onStep(step)
        }

        private fun journal() = PaykitMethodJournal(
            PaykitJsonFile(
                journalFile,
                ListSerializer(PaykitMethodAttempt.serializer()),
                canWrite = { isOpen },
            ) { emptyList() },
        )

        private fun method(rails: PaykitPaymentRails = this.rails): PaykitWalletPaymentMethod {
            val closesBefore = closes
            return PaykitWalletPaymentMethod(
                rails = rails,
                usdt = null,
                journal = journal,
                scope = appScope(Dispatchers.Unconfined, "PaykitLivePaymentRailsTest"),
                isWalletOpen = { closes == closesBefore },
            )
        }

        // Money leaves once [check], the payment's last one, passed.
        private suspend fun <T> handOver(sent: T, check: suspend () -> Unit): Result<T> = runCatching {
            reach(OnchainStep.HANDED_OVER)
            check()
            sends++
            sent
        }

        private suspend fun stubRails() {
            stubPreparedSend(repo) {
                handOver<OnchainSendOutcome>(OnchainSendOutcome.Accepted(TXID)) {
                    it.getArgument<suspend () -> Unit>(ON_PREPARED - 1)()
                }.recoverCatching { refusal -> throw OnchainSendNotDispatchedError(refusal) }
            }
            whenever(spark.canWithdraw(any())).thenReturn(true)
            whenever(spark.withdrawalTxidsTo(ADDRESS)).thenReturn(emptySet())
            whenever(spark.withdrawalOutcome(eq(ADDRESS), eq(1_000uL), eq(emptySet()), any()))
                .thenReturn(SparkWithdrawalOutcome.Unsent)
            whenever(spark.isWithdrawalSettling(any(), anyOrNull())).thenReturn(false)
            whenever(
                spark.withdraw(
                    eq(ADDRESS),
                    eq(1_000uL),
                    anyOrNull(),
                    anyOrNull(),
                    any(),
                    anyOrNull(),
                    any(),
                    any(),
                    any(),
                ),
            ).doSuspendableAnswer {
                handOver(TXID) {
                    val mayLeave = it.getArgument<suspend () -> Boolean>(RECHECK_BEFORE_SEND)()
                    if (!mayLeave) throw ServiceError.PaymentStoppedAtSubmission()
                }
            }
            whenever(swaps.isEnabled).thenReturn(true)
            whenever(swaps.route(eq(1_000uL), any(), any(), eq(0uL), anyOrNull()))
                .thenReturn(Result.success(swapRoute()))
            // The commit itself moves no money, and none follows it here.
            whenever(swaps.commit("quote")).doSuspendableAnswer {
                reach(OnchainStep.HANDED_OVER)
                Result.failure(AppError("no swap"))
            }
            whenever(trezor.broadcastRawTxAtBoundary(any(), anyOrNull(), any())).doSuspendableAnswer {
                handOver(SIGNED.txid) { it.getArgument<suspend () -> Unit>(2)() }
            }
        }

        private fun swapRoute() = PaykitRoute.Swap(
            PubkySwapRouteQuote(
                providerPubky = "provider",
                quoteId = "quote",
                endpoint = PaykitEndpoint(checkNotNull(PaykitBitcoin.onchainIdentifier(ADDRESS)), ADDRESS),
                deliveredSat = 1_000uL,
                lockSat = 1_000uL,
                debitSat = 1_100uL,
                serviceFeeSat = 50uL,
                providerOnchainFeeSat = 25uL,
                claimFeeSat = 25uL,
                totalFeeSat = 100uL,
                atomicity = "hold",
                validUntilUnix = 0uL,
                providersQuoted = 1u,
            ),
        )
    }

    private fun output(script: String, sats: Long) = TxOutput(script, null, null, sats, 0u)

    private fun serviceAt(tipHeight: UInt): LightningService {
        val node = mock<NodeStatus> { on { currentBestBlock } doReturn BestBlock(blockHash = "", height = tipHeight) }
        return mock { on { status } doReturn node }
    }

    private fun confirmed(height: UInt, timestamp: ULong) =
        ConfirmationStatus.Confirmed("00".repeat(32), height, timestamp)

    private fun transactions(vararg outputs: Pair<String, List<TxOutput>>) = mock<LightningService> {
        outputs.forEach { (txid, paid) ->
            val details = TransactionDetails(amountSats = 0L, inputs = emptyList(), outputs = paid)
            onBlocking { getTransactionDetails(eq(txid), any()) } doReturn details
        }
    }

    private fun rails(
        repo: LightningRepo,
        spark: SparkRepo = mock(),
        service: LightningService = mock(),
        store: PaykitWalletStore = mock(),
        wallet: WalletRepo = mock(),
        trezor: TrezorRepo = mock(),
        onchain: OnchainService = mock(),
        chain: SparkPayoutChain = mock(),
        activity: ActivityRepo = mock(),
        history: ActivityService = mock(),
        core: CoreService = mock(),
        metadata: PreActivityMetadataRepo = mock(),
        comments: Map<String, String> = emptyMap(),
        events: Flow<Event> = emptyFlow(),
        swaps: PubkySwapsRouteRepo = mock(),
        stage: PaykitPaymentPlanStage = PaykitPaymentPlanStage(),
        quickPay: QuickPayRepo = mock(),
    ): PaykitLivePaymentRails {
        whenever(repo.nodeEvents).thenReturn(events)
        whenever(core.onchain).thenReturn(onchain)
        whenever(core.activity).thenReturn(history)
        return PaykitLivePaymentRails(
            lightningRepo = { repo },
            lightningService = { service },
            sparkRepo = { spark },
            walletRepo = { wallet },
            coreService = { core },
            swaps = { swaps },
            trezorRepo = { trezor },
            currencyRepo = { mock<CurrencyRepo>() },
            chain = chain,
            settingsStore = mock<SettingsStore> { on { data } doReturn flowOf(SettingsData()) },
            store = store,
            stage = stage,
            cacheStore = mock<CacheStore> {
                on { data } doReturn flowOf(AppCacheData(pendingLightningMessages = comments))
            },
            activityRepo = { activity },
            preActivityMetadataRepo = { metadata },
            quickPayRepo = { quickPay },
            bgDispatcher = Dispatchers.Unconfined,
        )
    }

    private fun runningNode() = mock<LightningRepo> {
        on { lightningState } doReturn MutableStateFlow(LightningState(nodeLifecycleState = NodeLifecycleState.Running))
    }

    /** Pays after asking [checks] times whether the send may leave; returns what the send answered each time. */
    private suspend fun stubPayInvoice(
        repo: LightningRepo,
        result: Result<String> = Result.success(HASH),
        checks: Int = 2,
        rail: LightningRail = LightningRail.Ldk,
    ): List<Boolean> {
        val answers = mutableListOf<Boolean>()
        whenever(repo.payInvoiceRecheckedAtSubmission(any(), anyOrNull(), anyOrNull(), anyOrNull(), any(), any()))
            .doSuspendableAnswer {
                repeat(checks) { _ ->
                    answers += it.getArgument<suspend (LightningRail) -> Boolean>(ON_BEFORE_SEND)(rail)
                }
                result
            }
        return answers
    }

    /** What bitkit-core gives when the server refused its one broadcast for [reason]. */
    private fun refusal(reason: String = "min relay fee not met, 100 < 110"): Result<String> = Result.failure(
        BroadcastException.ElectrumException(
            "Broadcast failed: Electrum server error: \"sendrawtransaction RPC error -26: $reason\"",
        ),
    )

    private suspend fun broadcaster(result: Result<String>) = mock<TrezorRepo>().also { stubBroadcast(it, result) }

    private suspend fun stubBroadcast(trezor: TrezorRepo, result: Result<String>) {
        whenever(trezor.broadcastRawTxAtBoundary(any(), anyOrNull(), any())).doSuspendableAnswer {
            it.getArgument<suspend () -> Unit>(2)()
            result
        }
    }

    private suspend fun stubPreparedSend(
        repo: LightningRepo,
        answer: suspend (KInvocationOnMock) -> Result<OnchainSendOutcome>,
    ) {
        whenever(
            repo.sendOnChain(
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
        ).doSuspendableAnswer(answer)
    }

    private suspend fun stubSendOnChain(
        repo: LightningRepo,
        result: Result<OnchainSendOutcome> = Result.success(OnchainSendOutcome.Accepted(TXID)),
    ) {
        whenever(
            repo.sendOnChain(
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
        ).thenReturn(result)
    }

    private fun verifySendOnChain(
        repo: LightningRepo,
        utxos: List<SpendableUtxo>?,
        isMaxAmount: Boolean,
        tags: List<String> = emptyList(),
    ) = verifyBlocking(repo) {
        sendOnChain(
            any(), any(), anyOrNull(), eq(utxos), anyOrNull(), any(), anyOrNull(),
            eq(isMaxAmount), eq(tags), any(), any(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull(),
            paymentDeadlineAt = anyOrNull(),
            contactPublicKey = anyOrNull(),
            approvedMiningFeeSats = anyOrNull(),
            reviewHigherFee = anyOrNull(),
            recheckBeforeSubmission = any(),
            onPrepared = any(),
            paykitAttemptId = eq(ATTEMPT),
        )
    }

    private fun attempt(
        txid: String?,
        candidates: List<String>,
        evidence: OnchainSendEvidence = OnchainSendEvidence.Pending,
    ) = OnchainSendAttempt(
        walletId = "wallet",
        attemptId = "send",
        requestId = null,
        orderId = null,
        address = "bcrt1qpayee",
        amountSats = 1_000uL,
        isMaxAmount = false,
        feeRateSatsPerVByte = 2uL,
        isTransfer = false,
        channelId = null,
        tags = emptyList(),
        evidence = evidence,
        txid = txid,
        candidateTxids = candidates,
        paykitAttemptId = ATTEMPT,
    )

    private fun bolt11Payment(status: PaymentStatus, updatedAt: ULong = 0uL) = PaymentDetails(
        id = HASH,
        kind = PaymentKind.Bolt11(hash = HASH, preimage = null, secret = null, description = null, bolt11 = "bolt11"),
        amountMsat = 1_000_000uL,
        feePaidMsat = null,
        direction = PaymentDirection.OUTBOUND,
        status = status,
        latestUpdateTimestamp = updatedAt,
    )

    private fun payment(
        status: ConfirmationStatus,
        direction: PaymentDirection = PaymentDirection.OUTBOUND,
        txid: String = TXID,
    ) = PaymentDetails(
        id = txid,
        kind = PaymentKind.Onchain(txid = txid, status = status),
        amountMsat = 1_000_000uL,
        feePaidMsat = null,
        direction = direction,
        status = PaymentStatus.PENDING,
        latestUpdateTimestamp = 0uL,
    )
}
