package to.bitkit.services.paykit

import com.synonym.bitkitcore.LnurlPayData
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import org.junit.Test
import org.lightningdevkit.ldknode.ConfirmationStatus
import org.lightningdevkit.ldknode.PaymentDetails
import org.lightningdevkit.ldknode.PaymentDirection
import org.lightningdevkit.ldknode.PaymentKind
import org.lightningdevkit.ldknode.PaymentStatus
import org.lightningdevkit.ldknode.TransactionDetails
import org.lightningdevkit.ldknode.TxOutput
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyBlocking
import org.mockito.kotlin.whenever
import to.bitkit.data.CacheStore
import to.bitkit.data.paykit.PaykitWalletStore
import to.bitkit.env.Env
import to.bitkit.repositories.LightningRepo
import to.bitkit.repositories.OnchainSendAttempt
import to.bitkit.repositories.OnchainSendEvidence
import to.bitkit.repositories.PrivatePaykitAddressReservationRepo
import to.bitkit.repositories.PubkySwapsRouteRepo
import to.bitkit.repositories.SparkLightningSend
import to.bitkit.repositories.SparkReceivedLightning
import to.bitkit.repositories.SparkRepo
import to.bitkit.repositories.SparkState
import to.bitkit.repositories.WalletRepo
import to.bitkit.services.CoreService
import to.bitkit.services.LightningService
import to.bitkit.utils.AppError
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import breez_sdk_spark.PaymentStatus as SparkPaymentStatus

class PaykitLivePaymentRailsTest {
    companion object {
        private val TXID = "cc".repeat(32)
        private val REPLACEMENT = "dd".repeat(32)
        private val HASH = "aa".repeat(32)
        private const val ATTEMPT = "attempt"

        /** The position of `onPrepared` among `LightningRepo.sendOnChain`'s arguments. */
        private const val ON_PREPARED = 20
        private val SAVINGS_SEND =
            PaykitRailOnchainSend(PaykitRailOnchainSend.Route.SAVINGS, "bcrt1qpayee", 1_000uL, startedAtMs = 0L)
    }

    private fun lnurl(minSendable: ULong, maxSendable: ULong) = LnurlPayData(
        uri = "lnurl1payee",
        callback = "https://example.com/pay",
        minSendable = minSendable,
        maxSendable = maxSendable,
        metadataStr = "[]",
        commentAllowed = null,
        allowsNostr = false,
        nostrPubkey = null,
    )

    @Test
    fun `an lnurl accepts exactly the routed millisats within its limits`() {
        val data = lnurl(minSendable = 1_000uL, maxSendable = 2_000_000uL)

        assertTrue(PaykitLivePaymentRails.lnurlAccepts(data, 1_000uL))
        assertTrue(PaykitLivePaymentRails.lnurlAccepts(data, 2_000_000uL))
        assertFalse(PaykitLivePaymentRails.lnurlAccepts(data, 999uL))
        assertFalse(PaykitLivePaymentRails.lnurlAccepts(data, 2_000_001uL))
        assertFalse(PaykitLivePaymentRails.lnurlAccepts(lnurl(0uL, 1_000uL), 0uL))
    }

    @Test
    fun `an lnurl fixed to a fraction of a sat takes no whole-sat amount around it`() {
        val data = lnurl(minSendable = 500_500uL, maxSendable = 500_500uL)

        assertTrue(PaykitLivePaymentRails.lnurlAccepts(data, 500_500uL))
        assertFalse(PaykitLivePaymentRails.lnurlAccepts(data, 500_000uL))
        assertFalse(PaykitLivePaymentRails.lnurlAccepts(data, 501_000uL))
    }

    @Test
    fun `a savings send the journal holds is settled by its evidence`() {
        val pending = attempt(txid = TXID, candidates = listOf(TXID))

        assertEquals(PaykitRailOnchainStatus.Pending, PaykitLivePaymentRails.savingsStatus(TXID, pending, null))
        assertEquals(
            PaykitRailOnchainStatus.Sent(REPLACEMENT),
            PaykitLivePaymentRails.savingsStatus(
                TXID,
                attempt(REPLACEMENT, listOf(TXID, REPLACEMENT), evidence = OnchainSendEvidence.Accepted),
                null,
            ),
        )
    }

    @Test
    fun `a released savings send stays pending until its txid confirms, even once the wallet no longer knows it`() {
        val other = attempt(txid = REPLACEMENT, candidates = listOf(REPLACEMENT))

        assertEquals(PaykitRailOnchainStatus.Pending, PaykitLivePaymentRails.savingsStatus(TXID, other, null))
        assertEquals(PaykitRailOnchainStatus.Pending, PaykitLivePaymentRails.savingsStatus(TXID, null, emptyList()))
        assertEquals(
            PaykitRailOnchainStatus.Pending,
            PaykitLivePaymentRails.savingsStatus(TXID, null, listOf(payment(ConfirmationStatus.Unconfirmed))),
        )
        assertEquals(
            PaykitRailOnchainStatus.Sent(TXID),
            PaykitLivePaymentRails.savingsStatus(
                TXID,
                null,
                listOf(payment(ConfirmationStatus.Confirmed("00".repeat(32), height = 1u, timestamp = 1uL))),
            ),
        )
    }

    @Test
    fun `a payment both rails list is settled by a success, else held open by a pending one`() {
        val succeeded = PaykitRailPayment(PaykitRailPayment.Status.SUCCEEDED, "preimage", 1L)
        val pending = PaykitRailPayment(PaykitRailPayment.Status.PENDING, null, null)
        val failed = PaykitRailPayment(PaykitRailPayment.Status.FAILED, null, 2L)

        assertEquals(succeeded, PaykitLivePaymentRails.combined(failed, succeeded))
        assertEquals(succeeded, PaykitLivePaymentRails.combined(pending, succeeded))
        assertEquals(pending, PaykitLivePaymentRails.combined(failed, pending))
        assertEquals(pending, PaykitLivePaymentRails.combined(pending, failed))
        assertEquals(failed, PaykitLivePaymentRails.combined(failed, null))
        assertEquals(failed, PaykitLivePaymentRails.combined(null, failed))
        assertNull(PaykitLivePaymentRails.combined(null, null))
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
    fun `a spending fee quote sizes the payee's output as the largest kind, without taking an address`() = runTest {
        val wallet = mock<WalletRepo>()
        val sparkState = MutableStateFlow(SparkState(isReady = true, balanceSats = 50_000uL))
        val spark = mock<SparkRepo> { on { state } doReturn sparkState }
        whenever(spark.canWithdraw(any())).thenReturn(true)
        whenever(spark.withdrawalFeeSats(any(), any())).thenReturn(Result.success(300uL))

        val sut = rails(mock(), spark = spark, store = sendsStore(), wallet = wallet)

        assertEquals(300uL, sut.spendingOnchainFeeSats(25_000uL))

        verify(spark).withdrawalFeeSats(PaykitSavingsFee.placeholderAddress(Env.network), 25_000uL)
        verify(wallet, never()).getOnchainAddress()
        verifyBlocking(wallet, never()) { newAddress() }
    }

    @Test
    fun `a spark failure is not final while the node can't list its payments`() = runTest {
        val repo = mock<LightningRepo>()
        whenever(repo.listPaymentsOrNull()).thenReturn(null)
        whenever(repo.sparkLightningSend(HASH)).thenReturn(SparkLightningSend.Found(SparkPaymentStatus.FAILED, null))
        val sut = rails(repo)

        assertEquals(PaykitRailPayment.Status.PENDING, sut.lightningPayment(HASH)?.status)

        whenever(repo.listPaymentsOrNull()).thenReturn(emptyList())
        assertEquals(PaykitRailPayment.Status.FAILED, sut.lightningPayment(HASH)?.status)
    }

    @Test
    fun `a node attempt listed after a failed one is judged by the pending or paid retry`() = runTest {
        val repo = mock<LightningRepo>()
        whenever(repo.sparkLightningSend(HASH)).thenReturn(SparkLightningSend.NotFound)
        val sut = rails(repo)

        whenever(repo.listPaymentsOrNull())
            .thenReturn(listOf(bolt11Payment(PaymentStatus.PENDING), bolt11Payment(PaymentStatus.FAILED)))
        assertEquals(PaykitRailPayment.Status.PENDING, sut.lightningPayment(HASH)?.status)

        whenever(repo.listPaymentsOrNull())
            .thenReturn(listOf(bolt11Payment(PaymentStatus.SUCCEEDED), bolt11Payment(PaymentStatus.FAILED)))
        assertEquals(PaykitRailPayment.Status.SUCCEEDED, sut.lightningPayment(HASH)?.status)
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
    fun `an on-chain receive with no address proves a payment by what it paid its endpoint addresses`() = runTest {
        val repo = mock<LightningRepo>()
        val confirmed = ConfirmationStatus.Confirmed("00".repeat(32), height = 1u, timestamp = 7uL)
        whenever(repo.listPaymentsOrNull()).thenReturn(listOf(payment(confirmed, PaymentDirection.INBOUND)))
        val service = transaction(output("Endpoint", 600L), output("rotated", 400L), output("change", 5_000L))
        val reservations = reservations()
        whenever(reservations.endpointAddresses()).thenReturn(setOf("endpoint", "rotated"))
        val sut = rails(repo, service = service, reservations = reservations)

        assertEquals(7_000L, sut.receivedOnchain(TXID.uppercase(), null, 1_000uL))
        assertNull(sut.receivedOnchain(TXID, null, 1_001uL))

        whenever(repo.listPaymentsOrNull())
            .thenReturn(listOf(payment(ConfirmationStatus.Unconfirmed, PaymentDirection.INBOUND)))
        assertNull(sut.receivedOnchain(TXID, null, 1_000uL))

        // A self-send to an endpoint address is the wallet's own funds, not a payment received.
        whenever(repo.listPaymentsOrNull()).thenReturn(listOf(payment(confirmed)))
        assertNull(sut.receivedOnchain(TXID, null, 1_000uL))
    }

    @Test
    fun `an on-chain receive whose outputs sum past the largest amount still proves the payment`() = runTest {
        val repo = mock<LightningRepo>()
        val confirmed = ConfirmationStatus.Confirmed("00".repeat(32), height = 1u, timestamp = 7uL)
        whenever(repo.listPaymentsOrNull()).thenReturn(listOf(payment(confirmed, PaymentDirection.INBOUND)))
        // Summed without saturating, these wrap to 0.
        val service = transaction(output("a", Long.MAX_VALUE), output("b", Long.MAX_VALUE), output("c", 2L))
        val reservations = reservations()
        whenever(reservations.endpointAddresses()).thenReturn(setOf("a", "b", "c"))
        val sut = rails(repo, service = service, reservations = reservations)

        assertEquals(7_000L, sut.receivedOnchain(TXID, null, 1_000uL))
    }

    @Test
    fun `an on-chain receive to a named address counts only that address`() = runTest {
        val repo = mock<LightningRepo>()
        val confirmed = ConfirmationStatus.Confirmed("00".repeat(32), height = 1u, timestamp = 7uL)
        whenever(repo.listPaymentsOrNull()).thenReturn(listOf(payment(confirmed, PaymentDirection.INBOUND)))
        val service = transaction(output("Named", 600L), output("endpoint", 5_000L))
        val reservations = reservations()
        whenever(reservations.endpointAddresses()).thenReturn(setOf("endpoint"))
        val sut = rails(repo, service = service, reservations = reservations)

        assertEquals(7_000L, sut.receivedOnchain(TXID, "nAMED", 600uL))
        assertNull(sut.receivedOnchain(TXID, "named", 601uL))
        verify(reservations, never()).endpointAddresses()
    }

    @Test
    fun `an on-chain receive with no address never counts a close, sweep or withdrawal, nor a failed lookup`() =
        runTest {
            val repo = mock<LightningRepo>()
            val confirmed = ConfirmationStatus.Confirmed("00".repeat(32), height = 1u, timestamp = 7uL)
            whenever(repo.listPaymentsOrNull()).thenReturn(listOf(payment(confirmed, PaymentDirection.INBOUND)))
            val reservations = reservations()
            val sut = rails(repo, service = transaction(output("fresh", 1_000L)), reservations = reservations)

            // Paid to an address no endpoint carried, as a channel close, sweep or Spark withdrawal is.
            assertNull(sut.receivedOnchain(TXID, null, 1_000uL))

            whenever(reservations.endpointAddresses()).thenAnswer { throw TestError() }
            assertFailsWith<TestError> { sut.receivedOnchain(TXID, null, 1_000uL) }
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
    fun `a savings send with no txid noted stays pending without reading the wallet`() = runTest {
        val repo = mock<LightningRepo>()
        val sut = rails(repo, store = sendsStore(SAVINGS_SEND))

        assertEquals(PaykitRailOnchainStatus.Pending, sut.onchainSend(ATTEMPT))
        verifyBlocking(repo, never()) { currentOnchainSendAttempt() }
    }

    @Test
    fun `a savings send stopped after its record was saved stays pending with or without a txid`() = runTest {
        val repo = mock<LightningRepo>()
        whenever(repo.currentOnchainSendAttempt()).thenReturn(null)
        whenever(repo.listPaymentsOrNull()).thenReturn(emptyList())
        val dispatched = rails(repo, store = sendsStore(SAVINGS_SEND))

        // Dispatched, then the process died before the wallet noted any txid, and another send took its slot.
        assertEquals(PaykitRailOnchainStatus.Pending, dispatched.onchainSend(ATTEMPT))
        whenever(repo.currentOnchainSendAttempt())
            .thenReturn(attempt(txid = REPLACEMENT, candidates = listOf(REPLACEMENT)).copy(address = "bcrt1qother"))
        assertEquals(PaykitRailOnchainStatus.Pending, dispatched.onchainSend(ATTEMPT))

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
    fun `an attempt without a send record stays pending, and only a refusal mark makes it never sent`() = runTest {
        assertEquals(PaykitRailOnchainStatus.Pending, rails(mock(), store = sendsStore()).onchainSend(ATTEMPT))

        val refused = rails(mock(), store = sendsStore(SAVINGS_SEND.copy(notSent = true)))
        assertEquals(PaykitRailOnchainStatus.NeverSent, refused.onchainSend(ATTEMPT))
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

    private fun sendsStore(vararg sends: PaykitRailOnchainSend): PaykitWalletStore {
        val sendsFile = File.createTempFile("onchain-sends", ".json").apply { deleteOnExit() }
        PaykitJsonFile(sendsFile, MapSerializer(String.serializer(), PaykitRailOnchainSend.serializer())) { emptyMap() }
            .save(sends.associateBy { ATTEMPT })
        return mock {
            on { file(any()) } doReturn sendsFile
            on { writeFile(any()) } doAnswer { it.getArgument<() -> Unit>(0)() }
        }
    }

    private class TestError : AppError("test")

    private fun reservations() = mock<PrivatePaykitAddressReservationRepo> {
        onBlocking { endpointAddresses() } doReturn emptySet()
    }

    private fun output(address: String, sats: Long) = TxOutput("", null, address, sats, 0u)

    private fun transaction(vararg outputs: TxOutput) = mock<LightningService> {
        val details = TransactionDetails(amountSats = 0L, inputs = emptyList(), outputs = outputs.toList())
        onBlocking { getTransactionDetails(eq(TXID), any()) } doReturn details
    }

    private fun rails(
        repo: LightningRepo,
        spark: SparkRepo = mock(),
        service: LightningService = mock(),
        reservations: PrivatePaykitAddressReservationRepo = reservations(),
        store: PaykitWalletStore = mock(),
        wallet: WalletRepo = mock(),
    ) =
        PaykitLivePaymentRails(
            lightningRepo = { repo },
            lightningService = { service },
            sparkRepo = { spark },
            walletRepo = { wallet },
            coreService = { mock<CoreService>() },
            addressReservations = { reservations },
            swaps = { mock<PubkySwapsRouteRepo>() },
            store = store,
            stage = PaykitPaymentPlanStage(),
            cacheStore = mock<CacheStore>(),
        )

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
    )

    private fun bolt11Payment(status: PaymentStatus) = PaymentDetails(
        id = HASH,
        kind = PaymentKind.Bolt11(hash = HASH, preimage = null, secret = null, description = null, bolt11 = "bolt11"),
        amountMsat = 1_000_000uL,
        feePaidMsat = null,
        direction = PaymentDirection.OUTBOUND,
        status = status,
        latestUpdateTimestamp = 0uL,
    )

    private fun payment(
        status: ConfirmationStatus,
        direction: PaymentDirection = PaymentDirection.OUTBOUND,
    ) = PaymentDetails(
        id = TXID,
        kind = PaymentKind.Onchain(txid = TXID, status = status),
        amountMsat = 1_000_000uL,
        feePaidMsat = null,
        direction = direction,
        status = PaymentStatus.PENDING,
        latestUpdateTimestamp = 0uL,
    )
}
