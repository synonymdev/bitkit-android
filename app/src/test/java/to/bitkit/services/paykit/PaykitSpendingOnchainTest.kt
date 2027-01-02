package to.bitkit.services.paykit

import com.synonym.bitkitcore.PaykitEndpoint
import com.synonym.bitkitcore.PaykitRoute
import com.synonym.bitkitcore.PubkySwapRoutePayment
import com.synonym.bitkitcore.PubkySwapRouteQuote
import com.synonym.bitkitcore.ServiceRouteLeg
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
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
import org.mockito.kotlin.whenever
import to.bitkit.data.PaykitSwapHold
import to.bitkit.data.paykit.PaykitWalletStore
import to.bitkit.ext.paykitSats
import to.bitkit.repositories.PubkySwapFailedException
import to.bitkit.repositories.PubkySwapsRouteRepo
import to.bitkit.repositories.SparkRepo
import to.bitkit.repositories.SparkState
import to.bitkit.repositories.SparkWithdrawalOutcome
import to.bitkit.services.SparkError
import to.bitkit.utils.AppError
import to.bitkit.utils.ServiceError
import java.io.File
import java.io.IOException
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class PaykitSpendingOnchainTest {
    companion object {
        private const val ADDRESS = "bcrt1qpayee"
        private const val SATS = 20_000uL
        private val SWAP_QUOTE_FEE = 100uL + PaykitSpendingOnchain.holdRoutingAllowanceSats(SATS + 100uL)
        private const val PROVIDER = "provider"
        private val SWAP_QUOTE = PaykitSpendingQuote.Fee(SWAP_QUOTE_FEE, PROVIDER)
        private const val ATTEMPT = "attempt"
        private const val CONTACT = "pubky3rsduhcxpw74snwyct86m38c63j3pq8x4ycqikxg64roik8yw5xy"
        private const val SWAP_ID = "swap"
        private const val HOLD = "lnbcrt1hold"
        private const val HOLD_HASH = "hold-hash"
        private const val NOTE = "Swap"
        private val TXID = "cc".repeat(32)
        private val CLAIM_TXID = "dd".repeat(32)

        /** The position of `beforeSubmit` among `PaykitHoldPayer.payHold`'s arguments. */
        private const val BEFORE_SUBMIT = 3

        /** The position of `recheckBeforeSend` among `SparkRepo.withdraw`'s arguments. */
        private const val RECHECK_BEFORE_SEND = 6

        /** The position of `paymentId` among `SparkRepo.withdraw`'s arguments. */
        private const val PAYMENT_ID = 8
    }

    @get:Rule
    val folder = TemporaryFolder()

    private val sparkState = MutableStateFlow(SparkState())
    private val sparkRepo = mock<SparkRepo> {
        on { state } doReturn sparkState
        onBlocking { isWithdrawalSettling(any(), anyOrNull()) } doReturn false
    }
    private val swaps = mock<PubkySwapsRouteRepo>()
    private val holds = mock<PaykitHoldPayer> {
        onBlocking { payHold(any(), anyOrNull(), any(), any()) } doAnswer {
            it.getArgument<() -> Unit>(BEFORE_SUBMIT)()
        }
    }
    private val onTxid = mutableListOf<String>()
    private lateinit var file: File
    private lateinit var sut: PaykitSpendingOnchain

    @Before
    fun setUp() {
        file = File(folder.root, "onchain-sends.json")
        sut = spending()
        whenever(holds.lightningSpendableSats()).thenReturn(SATS * 2uL)
        whenever(holds.paymentHash(HOLD)).thenReturn(HOLD_HASH)
        whenever(holds.invoiceMsats(HOLD)).thenReturn((SATS + 100uL) * 1000uL)
        whenever { swaps.isHoldPaymentFailed(any()) }.thenReturn(false)
    }

    private fun spending() = PaykitSpendingOnchain(sparkRepo, swaps, holds, sends())

    private fun sends(store: PaykitWalletStore? = null): PaykitRailOnchainSends {
        val records = MapSerializer(String.serializer(), PaykitRailOnchainSend.serializer())
        return PaykitRailOnchainSends(PaykitJsonFile(file, records, store = store) { emptyMap() })
    }

    private suspend fun send(
        maxFeeSats: ULong? = null,
        tags: List<String> = emptyList(),
        contact: String? = null,
        swapProvider: String? = null,
        isWalletOpen: () -> Boolean = { true },
        onBegun: () -> Unit = {},
        beforeSubmit: () -> Unit = {},
    ) = sut.send(
        address = ADDRESS,
        sats = SATS,
        maxFeeSats = maxFeeSats,
        attemptId = ATTEMPT,
        note = NOTE,
        tags = tags,
        contact = contact,
        swapProvider = swapProvider,
        isWalletOpen = isWalletOpen,
        onBegun = onBegun,
        beforeSubmit = beforeSubmit,
        onTxid = { onTxid += it },
    )

    @Test
    fun `a transaction counts as an attempt's only once that is saved`() {
        val store = mock<PaykitWalletStore> {
            on { withFiles<Any?>(any()) } doAnswer { it.getArgument<() -> Any?>(0)() }
            on { writeFile(any()) } doAnswer { it.getArgument<() -> Unit>(0)() }
        }
        val spending = PaykitSpendingOnchain(sparkRepo, swaps, holds, sends(store))
        assertFalse(spending.claimSent(ATTEMPT, TXID), "Nothing is kept of it")
        spending.beginSignedSend(ATTEMPT, ADDRESS, SATS, TXID, { true }) {}
        whenever(store.writeFile(any())).thenAnswer { throw IOException("disk full") }

        assertFalse(spending.claimSent(ATTEMPT, TXID))

        assertNull(spending.record(ATTEMPT)?.txid)
    }

    private suspend fun sendSwap(
        maxFeeSats: ULong? = null,
        tags: List<String> = emptyList(),
        contact: String? = null,
        beforeSubmit: () -> Unit = {},
    ) = send(maxFeeSats, tags, contact, PROVIDER, beforeSubmit = beforeSubmit)

    private fun beginSavings(isWalletOpen: () -> Boolean = { true }, onBegun: () -> Unit = {}) =
        sut.beginSavingsSend(ATTEMPT, ADDRESS, SATS, isWalletOpen, onBegun)

    private fun beginSigned(
        txid: String = TXID,
        isWalletOpen: () -> Boolean = { true },
        onBegun: () -> Unit = {},
    ) = sut.beginSignedSend(ATTEMPT, ADDRESS, SATS, txid, isWalletOpen, onBegun)

    @Test
    fun `a savings send is saved before it goes out and keeps the txid it broadcast`() = runTest {
        beginSavings()
        assertEquals(PaykitRailOnchainSend.Route.SAVINGS, sends().send(ATTEMPT)?.route)
        assertNull(sends().send(ATTEMPT)?.candidateTxid)

        sut.noteSavingsBroadcast(ATTEMPT, TXID)

        assertEquals(TXID, sends().send(ATTEMPT)?.candidateTxid)
    }

    @Test
    fun `a send with no record, as after a restore onto a fresh store, is told apart from one that never went out`() =
        runTest {
            assertEquals(PaykitRailOnchainStatus.NoRecord, spending().status(ATTEMPT))
        }

    @Test
    fun `a send whose record can't be read stays pending, and its txid is left to the wallet`() = runTest {
        file.writeText("not json")

        assertEquals(PaykitRailOnchainStatus.Pending, spending().status(ATTEMPT))
        assertFalse(spending().isSent(TXID))
    }

    @Test
    fun `a savings send the rail refused before it went out is never sent`() = runTest {
        beginSavings()

        sut.noteNotSent(ATTEMPT)

        assertEquals(PaykitRailOnchainStatus.NeverSent, spending().status(ATTEMPT))
    }

    @Test
    fun `a savings send keeps the prepared transaction's txid from before it goes out`() = runTest {
        beginSavings()

        sut.notePrepared(ATTEMPT, TXID)

        assertEquals(TXID, sends().send(ATTEMPT)?.candidateTxid)
        assertFailsWith<PaykitRailNotSent> { sut.notePrepared("unknown", TXID) }
    }

    @Test
    fun `a savings send in doubt keeps every transaction it was sent again with`() = runTest {
        beginSavings()
        sut.noteRetried(ATTEMPT, listOf(TXID, CLAIM_TXID))

        sut.noteSavingsInDoubt(ATTEMPT, TXID)

        assertEquals(TXID, sends().send(ATTEMPT)?.candidateTxid)
        assertEquals(listOf(TXID, CLAIM_TXID), sends().send(ATTEMPT)?.retriedTxids)
    }

    @Test
    fun `a send whose record went with its wallet stops, and leaves nothing in the next one's file`() = runTest {
        beginSavings()
        file.writeText("{}")

        assertFailsWith<PaykitRailNotSent> { sut.notePrepared(ATTEMPT, TXID) }
        assertFailsWith<PaykitRailNotSent> { sut.noteRetried(ATTEMPT, listOf(TXID)) }
        assertFailsWith<PaykitRailInDoubt> { sut.noteSignedNotSent(ATTEMPT) }
        sut.noteReleased(ATTEMPT, releaseTxid = TXID, inputs = emptyList())

        assertEquals("{}", file.readText())
    }

    @Test
    fun `a send that starts once its wallet closed writes nothing into the next one's file`() = runTest {
        sparkReady()
        whenever(sparkRepo.withdrawalTxidsTo(ADDRESS)).thenReturn(emptySet())
        stubSwap()
        val store = PaykitWalletStore(folder.newFolder(), mock())
        // The next wallet's store is there already, so the file can be written.
        store.file("paykit.sqlite").writeText("")
        assertTrue(store.exists)
        file = store.file("onchain-sends.json")
        sut = PaykitSpendingOnchain(sparkRepo, swaps, holds, sends(store))
        val starts = listOf<suspend (isWalletOpen: () -> Boolean) -> Unit>(
            { send(isWalletOpen = it) },
            { send(swapProvider = PROVIDER, isWalletOpen = it) },
            { beginSavings(isWalletOpen = it) },
            { beginSigned(isWalletOpen = it) },
        )

        for ((index, start) in starts.withIndex()) {
            assertFailsWith<PaykitRailNotSent>("$index") { start { false } }
            assertFalse(file.exists(), "$index")
        }

        verify(sparkRepo, never())
            .withdraw(any(), any(), anyOrNull(), anyOrNull(), any(), anyOrNull(), any(), any(), any())
        verify(swaps, never()).commit(any())
        beginSavings()
        assertEquals(PaykitRailOnchainSend.Route.SAVINGS, sends(store).send(ATTEMPT)?.route)
    }

    @Test
    fun `a send counts as sent once it is on record, and hands nothing over when that can't be saved`() = runTest {
        sparkReady()
        whenever(sparkRepo.withdrawalTxidsTo(ADDRESS)).thenReturn(emptySet())
        stubSwap()
        val failure = AppError("disk full")
        val starts = listOf<suspend (onBegun: () -> Unit) -> Unit>(
            { send(onBegun = it) },
            { send(swapProvider = PROVIDER, onBegun = it) },
            { beginSavings(onBegun = it) },
            { beginSigned(onBegun = it) },
        )

        for ((index, start) in starts.withIndex()) {
            file.delete()
            var saved: PaykitRailOnchainSend? = null
            val error = assertFails("$index") {
                start {
                    saved = sends().send(ATTEMPT)
                    throw failure
                }
            }

            assertSame(failure, error, "$index")
            assertEquals(false, saved?.notSent, "$index")
            assertEquals(PaykitRailOnchainStatus.NeverSent, spending().status(ATTEMPT), "$index")
        }
        verify(sparkRepo, never())
            .withdraw(any(), any(), anyOrNull(), anyOrNull(), any(), anyOrNull(), any(), any(), any())
        verify(swaps, never()).route(any(), any(), any(), any(), anyOrNull())
    }

    @Test
    fun `a signed send that may be out already counts as sent first, and else keeps its record`() = runTest {
        val failure = AppError("disk full")
        beginSigned()
        assertSame(failure, assertFails { beginSigned(onBegun = { throw failure }) }, "Nothing is out yet")
        sut.notePrepared(ATTEMPT, TXID)
        val record = sends().send(ATTEMPT)

        assertFailsWith<PaykitRailInDoubt> { beginSigned(onBegun = { throw failure }) }
        assertFailsWith<PaykitRailInDoubt> { beginSigned(txid = CLAIM_TXID, onBegun = { throw failure }) }
        assertEquals(record, sends().send(ATTEMPT))

        var begun = 0
        assertTrue(beginSigned(onBegun = { begun++ }))
        assertFailsWith<PaykitRailInDoubt> { beginSigned(txid = CLAIM_TXID, onBegun = { begun++ }) }
        assertEquals(2, begun)
    }

    @Test
    fun `a signed send isn't begun while the sends can't be read, and what they hold decides once they can`() =
        runTest {
            beginSigned()
            sut.notePrepared(ATTEMPT, TXID)
            val kept = file.readText()
            file.writeText("not json")

            var begun = 0
            assertFailsWith<PaykitRailInDoubt> { beginSigned(onBegun = { begun++ }) }
            assertEquals(0, begun)
            assertEquals(PaykitRailOnchainStatus.Pending, sut.status(ATTEMPT))

            file.writeText(kept)
            assertEquals(PaykitRailOnchainStatus.Pending, sut.status(ATTEMPT), "The earlier send may be out")
            file.delete()
            assertEquals(PaykitRailOnchainStatus.NoRecord, sut.status(ATTEMPT))
        }

    @Test
    fun `a ready spark that covers the amount withdraws and saves the txid`() = runTest {
        sparkReady()
        whenever(sparkRepo.withdrawalTxidsTo(ADDRESS)).thenReturn(emptySet())
        stubWithdraw(Result.success(TXID))

        assertEquals(TXID, send())
        assertEquals(listOf(TXID), onTxid)
        assertTrue(spending().isSent(TXID))
        verify(swaps, never()).route(any(), any(), any(), any(), anyOrNull())
    }

    @Test
    fun `a reviewed spark withdrawal that sent nothing goes out by no swap and is marked never sent`() = runTest {
        sparkReady()
        whenever(sparkRepo.withdrawalTxidsTo(ADDRESS)).thenReturn(emptySet())
        stubWithdraw(Result.failure(SparkError.WithdrawalNotSent()))
        stubSwap()

        assertFailsWith<PaykitRailNotSent> { send() }

        verify(swaps, never()).route(any(), any(), any(), any(), anyOrNull())
        assertEquals(PaykitRailOnchainStatus.NeverSent, spending().status(ATTEMPT))
    }

    @Test
    fun `a reviewed withdrawal spark can't make any more sends nothing and says the route changed`() = runTest {
        sparkReady(balanceSats = SATS - 1uL)
        stubSwap()

        val error = assertFailsWith<PaykitRailNotSent> { send() }

        assertEquals(PaykitPaymentFailure.ROUTE_CHANGED, error.failure)
        verify(swaps, never()).route(any(), any(), any(), any(), anyOrNull())
    }

    @Test
    fun `a reviewed swap goes out by its provider only, also once spark could withdraw`() = runTest {
        sparkReady()
        stubSwap()
        assertFailsWith<PaykitRailInDoubt> { sendSwap() }

        verify(swaps).route(eq(SATS), any(), any(), eq(0uL), eq(PROVIDER))
        verify(sparkRepo, never())
            .withdraw(any(), any(), anyOrNull(), anyOrNull(), any(), anyOrNull(), any(), any(), any())
    }

    @Test
    fun `a reviewed swap its provider doesn't offer any more sends nothing and says the route changed`() = runTest {
        stubSwap()
        whenever(swaps.route(eq(SATS), any(), any(), eq(0uL), eq(PROVIDER)))
            .thenReturn(Result.failure(IllegalStateException("no quote")))

        val error = assertFailsWith<PaykitRailNotSent> { sendSwap() }

        assertEquals(PaykitPaymentFailure.ROUTE_CHANGED, error.failure)
        verify(swaps, never()).commit(any())
        assertEquals(PaykitRailOnchainStatus.NeverSent, spending().status(ATTEMPT))
    }

    @Test
    fun `a swap is on record with its label before its hold payment leaves`() = runTest {
        stubSwap()

        assertFailsWith<PaykitRailInDoubt> { sendSwap() }

        // Labelled before the hold goes out, so its row shows the payment and its note.
        inOrder(holds) {
            verify(holds).labelHold(HOLD_HASH, PaykitSwapHold(deliveredSats = SATS, note = NOTE))
            verify(holds).payHold(eq(HOLD), isNull(), any(), any())
        }
        verify(swaps).watchHold(SWAP_ID, HOLD_HASH)
        assertEquals(PaykitRailOnchainSend.Route.SWAP, sends().send(ATTEMPT)?.route)
    }

    @Test
    fun `a payment to whom an earlier withdrawal may still reach goes out by no swap`() = runTest {
        stubSwap()
        whenever(sparkRepo.withdrawalTxidsTo(ADDRESS)).thenReturn(emptySet())
        stubWithdraw(Result.failure(SparkError.WithdrawalPending()))
        whenever(sparkRepo.isWithdrawalSettling(ADDRESS, CONTACT)).thenReturn(true)

        sparkReady()

        for (swapProvider in listOf(null, PROVIDER)) {
            val error = assertFailsWith<PaykitRailNotSent> { send(contact = CONTACT, swapProvider = swapProvider) }
            assertEquals(PaykitPaymentFailure.WITHDRAWAL_SETTLING, error.failure)
        }

        verify(swaps, never()).commit(any())
        verify(holds, never()).payHold(any(), anyOrNull(), any(), any())
    }

    @Test
    fun `a withdrawal names whom it pays`() = runTest {
        sparkReady()
        whenever(sparkRepo.withdrawalTxidsTo(ADDRESS)).thenReturn(emptySet())
        stubWithdraw(Result.success(TXID))

        send(contact = CONTACT)

        verify(sparkRepo)
            .withdraw(eq(ADDRESS), eq(SATS), eq(CONTACT), anyOrNull(), any(), anyOrNull(), any(), any(), any())
    }

    @Test
    fun `the tags the user gave go with the withdrawal, or with the hold of the swap`() = runTest {
        val tags = listOf("coffee")
        sparkReady()
        whenever(sparkRepo.withdrawalTxidsTo(ADDRESS)).thenReturn(emptySet())
        stubWithdraw(Result.success(TXID))
        stubSwap()

        send(tags = tags)
        assertFailsWith<PaykitRailInDoubt> { sendSwap(tags = tags) }

        verify(sparkRepo)
            .withdraw(eq(ADDRESS), eq(SATS), anyOrNull(), anyOrNull(), eq(tags), anyOrNull(), any(), any(), any())
        verify(holds).payHold(eq(HOLD), isNull(), eq(tags), any())
    }

    @Test
    fun `a payment refused right before it leaves spending sends nothing and commits no swap`() = runTest {
        val refusal = PaykitRailNotSent("request ended", PaykitPaymentFailure.REQUEST_EXPIRED)
        sparkReady()
        whenever(sparkRepo.withdrawalTxidsTo(ADDRESS)).thenReturn(emptySet())
        whenever(
            sparkRepo.withdraw(
                eq(ADDRESS),
                eq(SATS),
                anyOrNull(),
                anyOrNull(),
                any(),
                anyOrNull(),
                any(),
                any(),
                any(),
            ),
        ).doSuspendableAnswer {
            assertFalse(it.getArgument<suspend () -> Boolean>(RECHECK_BEFORE_SEND)())
            Result.failure(ServiceError.PaymentStoppedAtSubmission())
        }
        stubSwap()

        for (swapProvider in listOf(null, PROVIDER)) {
            val error = assertFailsWith<PaykitRailNotSent> { send(swapProvider = swapProvider) { throw refusal } }
            assertSame(refusal, error)
        }

        verify(swaps, never()).commit(any())
        assertEquals(PaykitRailOnchainStatus.NeverSent, spending().status(ATTEMPT))
    }

    @Test
    fun `a payment that ends while its swap is quoted commits none`() = runTest {
        val refusal = PaykitRailNotSent("request ended", PaykitPaymentFailure.REQUEST_EXPIRED)
        var hasEnded = false
        stubSwap()
        whenever(swaps.route(eq(SATS), any(), any(), eq(0uL), anyOrNull())).doSuspendableAnswer {
            hasEnded = true
            Result.success(swapRoute(SATS))
        }

        val error = assertFailsWith<PaykitRailNotSent> { sendSwap { if (hasEnded) throw refusal } }

        assertSame(refusal, error)
        verify(swaps, never()).commit(any())
        assertEquals(PaykitRailOnchainStatus.NeverSent, spending().status(ATTEMPT))
    }

    @Test
    fun `a payment refused once its swap was committed pays no hold invoice`() = runTest {
        val refusal = PaykitRailNotSent("request ended", PaykitPaymentFailure.REQUEST_EXPIRED)
        var checks = 0
        stubSwap()

        val error = assertFailsWith<PaykitRailNotSent> { sendSwap { if (++checks == 2) throw refusal } }

        assertEquals(PaykitPaymentFailure.REQUEST_EXPIRED, error.failure)
        verify(swaps).commit("quote")
        verify(swaps).dropFailedSwap(SWAP_ID)
        assertEquals(PaykitRailOnchainStatus.NeverSent, spending().status(ATTEMPT))
    }

    @Test
    fun `a swap whose record went with its wallet pays no hold invoice`() = runTest {
        var checks = 0
        stubSwap()

        assertFailsWith<PaykitRailNotSent> { sendSwap { if (++checks == 2) file.writeText("{}") } }

        verify(swaps).dropFailedSwap(SWAP_ID)
        verify(swaps, never()).claimInBackground(any(), any())
        assertEquals("{}", file.readText())
    }

    @Test
    fun `a spark withdrawal in doubt goes out by no swap`() = runTest {
        sparkReady()
        whenever(sparkRepo.withdrawalTxidsTo(ADDRESS)).thenReturn(emptySet())
        stubWithdraw(Result.failure(SparkError.WithdrawalNotCompleted()))
        whenever(sparkRepo.withdrawalOutcome(eq(ADDRESS), eq(SATS), eq(emptySet()), any()))
            .thenReturn(SparkWithdrawalOutcome.Unknown)
        whenever(swaps.isEnabled).thenReturn(true)

        assertFailsWith<PaykitRailInDoubt> { send() }

        verify(swaps, never()).route(any(), any(), any(), any(), anyOrNull())
    }

    @Test
    fun `a spark withdrawal returning its payment id is found by txid after a restart`() = runTest {
        sparkReady()
        whenever(sparkRepo.withdrawalTxidsTo(ADDRESS)).thenReturn(setOf("earlier"))
        stubWithdraw(Result.success("spark-payment-id"))
        assertFailsWith<PaykitRailInDoubt> { send() }

        whenever(sparkRepo.withdrawalOutcome(eq(ADDRESS), eq(SATS), eq(setOf("earlier")), any()))
            .thenReturn(SparkWithdrawalOutcome.Sent(TXID))
        val restarted = spending()

        assertEquals(PaykitRailOnchainStatus.Sent(TXID), restarted.status(ATTEMPT))
        assertTrue(restarted.isSent(TXID))
    }

    @Test
    fun `a withdrawal the app died in is told only by the id it was handed over with`() = runTest {
        sparkReady()
        whenever(sparkRepo.withdrawalTxidsTo(ADDRESS)).thenReturn(emptySet())
        var paymentId: String? = null
        whenever(
            sparkRepo.withdraw(
                eq(ADDRESS),
                eq(SATS),
                anyOrNull(),
                anyOrNull(),
                any(),
                anyOrNull(),
                any(),
                any(),
                any(),
            ),
        ).doSuspendableAnswer {
            paymentId = it.getArgument(PAYMENT_ID)
            throw CancellationException("killed")
        }
        assertFailsWith<CancellationException> { send() }

        // Another payment of the same amount to the address went out after the restart.
        sends().begin("another", sparkSend("another-id").copy(txid = CLAIM_TXID)) { true }
        val id = checkNotNull(paymentId)
        whenever(sparkRepo.withdrawalOutcome(ADDRESS, SATS, setOf(CLAIM_TXID), id))
            .thenReturn(SparkWithdrawalOutcome.Unsent, SparkWithdrawalOutcome.Sent(TXID))

        assertEquals(PaykitRailOnchainStatus.Failed, spending().status(ATTEMPT))
        assertEquals(PaykitRailOnchainStatus.Sent(TXID), spending().status(ATTEMPT))
    }

    @Test
    fun `a withdrawal saved without an id stays open when its match paid for another attempt`() = runTest {
        sends().begin(ATTEMPT, sparkSend(paymentId = null)) { true }
        sends().begin("another", sparkSend("another-id").copy(txid = TXID)) { true }
        // Only the other attempt's withdrawal is left out, and a stale list can still give it.
        whenever(sparkRepo.withdrawalOutcome(eq(ADDRESS), eq(SATS), any(), isNull()))
            .thenReturn(SparkWithdrawalOutcome.Sent(TXID))

        assertEquals(PaykitRailOnchainStatus.Pending, spending().status(ATTEMPT))
        assertNull(sends().send(ATTEMPT)?.txid)
    }

    private fun sparkSend(paymentId: String?) = PaykitRailOnchainSend(
        route = PaykitRailOnchainSend.Route.SPARK,
        address = ADDRESS,
        sats = SATS,
        startedAtMs = 0L,
        paymentId = paymentId,
    )

    @Test
    fun `without spark or swaps nothing goes out`() = runTest {
        assertFailsWith<PaykitRailNotSent> { send() }
        assertNull(sends().send(ATTEMPT))

        assertFailsWith<PaykitRailNotSent> { sendSwap() }
        assertNull(sends().send(ATTEMPT))
    }

    @Test
    fun `a quote for another amount or address commits nothing`() = runTest {
        whenever(swaps.isEnabled).thenReturn(true)
        whenever(swaps.route(eq(SATS), any(), any(), eq(0uL), anyOrNull()))
            .thenReturn(Result.success(swapRoute(SATS - 1uL)))

        assertFailsWith<PaykitRailNotSent> { sendSwap() }

        verify(swaps, never()).commit(any())
    }

    @Test
    fun `a swap goes out whichever way its address is written`() = runTest {
        stubSwap()
        val address = ADDRESS.uppercase()
        whenever(swaps.route(eq(SATS), any(), any(), eq(0uL), anyOrNull()))
            .thenReturn(Result.success(swapRoute(SATS, address)))
        whenever(swaps.commit("quote")).thenReturn(Result.success(swapPayment(address = address)))

        assertFailsWith<PaykitRailInDoubt> { sendSwap() }

        verify(holds).payHold(eq(HOLD), anyOrNull(), any(), any())
    }

    @Test
    fun `a swap or hold invoice debiting more than quoted is dropped and pays nothing`() = runTest {
        stubSwap()
        whenever(swaps.commit("quote")).thenReturn(Result.success(swapPayment(debitSat = SATS + 101uL)))
        whenever(holds.invoiceMsats(HOLD)).thenReturn((SATS + 101uL) * 1000uL)

        assertFailsWith<PaykitRailNotSent> { sendSwap() }

        whenever(swaps.commit("quote")).thenReturn(Result.success(swapPayment()))
        assertFailsWith<PaykitRailNotSent> { sendSwap() }

        verify(swaps, times(2)).dropFailedSwap(SWAP_ID)
        verify(holds, never()).payHold(any(), anyOrNull(), any(), any())
        assertEquals(PaykitRailOnchainStatus.NeverSent, spending().status(ATTEMPT))
    }

    @Test
    fun `a swap stopped before its hold invoice is paid sent nothing, also once it was committed`() = runTest {
        stubSwap()
        val stop = IllegalStateException("app killed")
        var afterCommit: PaykitRailOnchainStatus? = null
        whenever(swaps.watchHold(any(), any())).doSuspendableAnswer {
            afterCommit = spending().status(ATTEMPT)
            throw stop
        }

        assertSame(stop, assertFailsWith<IllegalStateException> { sendSwap() })

        verify(swaps).commit("quote")
        verify(holds, never()).payHold(any(), anyOrNull(), any(), any())
        assertEquals(PaykitRailOnchainStatus.NeverSent, afterCommit)
        assertEquals(PaykitRailOnchainStatus.NeverSent, spending().status(ATTEMPT))
    }

    @Test
    fun `a swap is on record before its hold payment leaves, and stays pending from then on`() = runTest {
        stubSwap()
        var whileLeaving: PaykitRailOnchainStatus? = null
        whenever(holds.payHold(any(), anyOrNull(), any(), any())).doSuspendableAnswer {
            it.getArgument<() -> Unit>(BEFORE_SUBMIT)()
            whileLeaving = spending().status(ATTEMPT)
        }
        whenever(swaps.claimTxid(SWAP_ID)).thenReturn(Result.success(null))

        assertFailsWith<PaykitRailInDoubt> { sendSwap() }

        assertEquals(PaykitRailOnchainStatus.Pending, whileLeaving)
        assertEquals(HOLD_HASH, spending().record(ATTEMPT)?.holdHash)
    }

    @Test
    fun `a refused hold invoice drops the swap and marks its send never sent`() = runTest {
        stubSwap()
        whenever(holds.payHold(eq(HOLD), isNull(), any(), any())).thenAnswer { throw PaykitRailNotSent("refused") }

        assertFailsWith<PaykitRailNotSent> { sendSwap() }

        verify(swaps).dropFailedSwap(SWAP_ID)
        assertEquals(PaykitRailOnchainStatus.NeverSent, spending().status(ATTEMPT))
    }

    @Test
    fun `a hold payment left pending keeps the swap claiming`() = runTest {
        stubSwap()
        whenever(holds.payHold(eq(HOLD), isNull(), any(), any())).thenAnswer {
            it.getArgument<() -> Unit>(BEFORE_SUBMIT)()
            error("payment pending")
        }

        assertFailsWith<PaykitRailInDoubt> { sendSwap() }

        verify(swaps, never()).dropFailedSwap(any())
        verify(swaps).claimInBackground(eq(SWAP_ID), any())
        assertEquals(SWAP_ID, sends().send(ATTEMPT)?.swapId)
        assertEquals(HOLD_HASH, spending().record(ATTEMPT)?.holdHash)
    }

    @Test
    fun `a swap's claim txid is saved once claimed and read after a restart`() = runTest {
        stubSwap()
        var onClaim: (suspend (String) -> Unit)? = null
        whenever(swaps.claimInBackground(eq(SWAP_ID), any())).thenAnswer {
            @Suppress("UNCHECKED_CAST")
            onClaim = it.arguments[1] as suspend (String) -> Unit
            Unit
        }
        assertFailsWith<PaykitRailInDoubt> { sendSwap() }
        assertFalse(spending().isSent(CLAIM_TXID))

        requireNotNull(onClaim)(CLAIM_TXID)

        assertEquals(listOf(CLAIM_TXID), onTxid)
        assertEquals(PaykitRailOnchainStatus.Sent(CLAIM_TXID), spending().status(ATTEMPT))
        assertTrue(spending().isSent(CLAIM_TXID))
    }

    @Test
    fun `a swap claimed while the app was closed is read from bitkit-core`() = runTest {
        stubSwap()
        assertFailsWith<PaykitRailInDoubt> { sendSwap() }
        whenever(swaps.claimTxid(SWAP_ID)).thenReturn(Result.success(null), Result.success(CLAIM_TXID))
        val restarted = spending()

        assertEquals(PaykitRailOnchainStatus.Pending, restarted.status(ATTEMPT))
        assertEquals(PaykitRailOnchainStatus.Sent(CLAIM_TXID), restarted.status(ATTEMPT))
        assertTrue(spending().isSent(CLAIM_TXID))
    }

    @Test
    fun `a lookup during a spark withdrawal's prepare writes nothing`() = runTest {
        sparkReady()
        whenever(sparkRepo.withdrawalTxidsTo(ADDRESS)).thenReturn(emptySet())
        whenever(sparkRepo.withdrawalOutcome(eq(ADDRESS), eq(SATS), eq(emptySet()), any()))
            .thenReturn(SparkWithdrawalOutcome.Unsent)
        var duringPrepare: PaykitRailOnchainStatus? = null
        var savedBefore: PaykitRailOnchainSend? = null
        whenever(
            sparkRepo.withdraw(
                eq(ADDRESS),
                eq(SATS),
                anyOrNull(),
                anyOrNull(),
                any(),
                anyOrNull(),
                any(),
                any(),
                any(),
            ),
        ).doSuspendableAnswer {
            savedBefore = sends().send(ATTEMPT)
            duringPrepare = spending().status(ATTEMPT)
            Result.success("spark-payment-id")
        }

        assertFailsWith<PaykitRailInDoubt> { send() }

        assertEquals(PaykitRailOnchainStatus.Failed, duringPrepare)
        assertEquals(checkNotNull(savedBefore), sends().send(ATTEMPT))
        // Sent once Spark has its txid: the read during the prepare left no mark that ends it unpaid.
        whenever(sparkRepo.withdrawalOutcome(eq(ADDRESS), eq(SATS), eq(emptySet()), any()))
            .thenReturn(SparkWithdrawalOutcome.Sent(TXID))
        assertEquals(PaykitRailOnchainStatus.Sent(TXID), spending().status(ATTEMPT))
    }

    @Test
    fun `a failed swap fails the send, an unreadable one stays pending`() = runTest {
        stubSwap()
        assertFailsWith<PaykitRailInDoubt> { sendSwap() }
        whenever(swaps.claimTxid(SWAP_ID)).thenReturn(
            Result.failure(IllegalStateException("offline")),
            Result.failure(PubkySwapFailedException(SWAP_ID, "expired")),
        )

        assertEquals(PaykitRailOnchainStatus.Pending, spending().status(ATTEMPT))
        assertEquals(PaykitRailOnchainStatus.Failed, spending().status(ATTEMPT))
    }

    @Test
    fun `a swap ends once its hold payment failed, and waits for the claim while the hold is in flight or paid`() =
        runTest {
            stubSwap()
            assertFailsWith<PaykitRailInDoubt> { sendSwap() }
            whenever(swaps.claimTxid(SWAP_ID)).thenReturn(Result.success(null))
            whenever(swaps.isHoldPaymentFailed(HOLD_HASH)).thenReturn(false, true)

            assertEquals(PaykitRailOnchainStatus.Pending, spending().status(ATTEMPT))
            verify(swaps, never()).dropFailedSwap(any())
            assertEquals(PaykitRailOnchainStatus.Failed, spending().status(ATTEMPT))
            verify(swaps).dropFailedSwap(SWAP_ID)
        }

    @Test
    fun `a swap whose claim can't be read stays pending even with its hold payment failed`() = runTest {
        stubSwap()
        assertFailsWith<PaykitRailInDoubt> { sendSwap() }
        whenever(swaps.claimTxid(SWAP_ID)).thenReturn(Result.failure(IllegalStateException("offline")))
        whenever(swaps.isHoldPaymentFailed(HOLD_HASH)).thenReturn(true)

        assertEquals(PaykitRailOnchainStatus.Pending, spending().status(ATTEMPT))
        verify(swaps, never()).dropFailedSwap(any())
    }

    @Test
    fun `the reviewed fee caps spark's debit, and a fee rise sends nothing`() = runTest {
        val maxFeeSats = 300uL
        sparkReady()
        whenever(sparkRepo.withdrawalTxidsTo(ADDRESS)).thenReturn(emptySet())
        whenever(
            sparkRepo.withdraw(
                eq(ADDRESS),
                eq(SATS),
                anyOrNull(),
                eq(SATS + maxFeeSats),
                any(),
                anyOrNull(),
                any(),
                any(),
                any(),
            ),
        ).thenReturn(Result.failure(SparkError.WithdrawalFeeChanged()))
        stubSwap()

        val error = assertFailsWith<PaykitRailNotSent> { send(maxFeeSats = maxFeeSats) }

        assertEquals(PaykitPaymentFailure.FEE_CHANGED, error.failure)
        verify(swaps, never()).commit(any())
    }

    @Test
    fun `a swap whose fee and funding allowance exceed the reviewed fee commits nothing`() = runTest {
        stubSwap()

        val error = assertFailsWith<PaykitRailNotSent> { sendSwap(maxFeeSats = SWAP_QUOTE_FEE - 1uL) }

        assertEquals(PaykitPaymentFailure.FEE_CHANGED, error.failure)
        verify(swaps, never()).commit(any())
    }

    @Test
    fun `spending quotes spark's withdrawal fee when spark covers the amount`() = runTest {
        sparkReady()
        stubWithdrawal(Result.success(withdrawalLeg(feeSats = 300uL)))

        assertEquals(PaykitSpendingQuote.Fee(300uL, swapProvider = null), sut.quote(ADDRESS, SATS))

        verify(swaps, never()).route(any(), any(), any(), any(), anyOrNull())
    }

    @Test
    fun `without spark spending quotes the swap's fee with its funding allowance and caps the hold's routing fee`() =
        runTest {
            stubSwap()
            stubWithdrawal(Result.success(null))
            val quote = assertIs<PaykitSpendingQuote.Fee>(sut.quote(ADDRESS, SATS))
            verify(swaps, never()).commit(any())
            val fee = quote.sats

            assertFailsWith<PaykitRailInDoubt> { sendSwap(maxFeeSats = fee) }

            // 100 sats of swap fee, and 1% of the 20,100 sats debited plus 50 for the hold's routing.
            assertEquals(351uL, fee)
            assertEquals(PROVIDER, quote.swapProvider)
            verify(swaps).commit("quote")
            verify(holds).payHold(eq(HOLD), eq(251uL), any(), any())
        }

    @Test
    fun `a spark quote that fails falls back to the swap's fee, and no route quotes nothing`() = runTest {
        sparkReady()
        stubWithdrawal(Result.failure(SparkError.NotConnected()))
        stubSwap()

        assertEquals(SWAP_QUOTE, sut.quote(ADDRESS, SATS))

        whenever(swaps.isEnabled).thenReturn(false)
        assertEquals(PaykitSpendingQuote.NoRoute, sut.quote(ADDRESS, SATS))
    }

    @Test
    fun `a payment that takes no swap is quoted none`() = runTest {
        stubWithdrawal(Result.success(null))
        stubSwap()

        assertEquals(PaykitSpendingQuote.NoRoute, sut.quote(ADDRESS, SATS, CONTACT, allowsSwap = false))

        verify(swaps, never()).route(any(), any(), any(), any(), anyOrNull())
    }

    @Test
    fun `a spark that covers the amount but not its withdrawal fee quotes the swap's fee`() = runTest {
        sparkReady(balanceSats = SATS + 100uL)
        stubWithdrawal(Result.failure(SparkError.WithdrawalOverBalance()))
        stubSwap()

        assertEquals(SWAP_QUOTE, sut.quote(ADDRESS, SATS))

        whenever(swaps.isEnabled).thenReturn(false)
        assertEquals(PaykitSpendingQuote.BalanceShort, sut.quote(ADDRESS, SATS))
    }

    @Test
    fun `a spending balance below the amount is short`() = runTest {
        sparkReady(balanceSats = SATS - 1uL)
        stubWithdrawal(Result.success(null))
        whenever(holds.lightningSpendableSats()).thenReturn(SATS - 1uL)

        assertEquals(PaykitSpendingQuote.BalanceShort, sut.quote(ADDRESS, SATS))
    }

    @Test
    fun `an earlier withdrawal still settling is why spending can't pay, and is never paid around by a swap`() =
        runTest {
            sparkReady()
            stubSwap()

            stubWithdrawal(Result.failure(SparkError.WithdrawalPending()))
            whenever(sparkRepo.isWithdrawalSettling(ADDRESS, CONTACT)).thenReturn(true)
            assertEquals(PaykitSpendingQuote.WithdrawalSettling, sut.quote(ADDRESS, SATS, CONTACT))
            verify(swaps, never()).route(any(), any(), any(), any(), anyOrNull())

            // One to someone else leaves this payment to a swap.
            assertEquals(SWAP_QUOTE, sut.quote(ADDRESS, SATS))
            whenever(swaps.isEnabled).thenReturn(false)
            assertEquals(PaykitSpendingQuote.WithdrawalSettling, sut.quote(ADDRESS, SATS))
        }

    private suspend fun stubWithdrawal(leg: Result<ServiceRouteLeg?>) {
        whenever(sparkRepo.withdrawalRouteLeg(any(), eq(SATS))).thenReturn(leg)
    }

    private fun withdrawalLeg(feeSats: ULong) = ServiceRouteLeg(
        service = "spark",
        endpoint = PaykitEndpoint("btc-bitcoin-p2wpkh", ADDRESS),
        delivered = paykitSats(SATS),
        debit = paykitSats(SATS + feeSats),
        atomicity = "",
        validUntilUnix = 0uL,
    )

    private fun sparkReady(balanceSats: ULong = SATS * 2uL) {
        sparkState.value = SparkState(isReady = true, balanceSats = balanceSats)
        whenever(sparkRepo.canWithdraw(any())).thenAnswer { (it.arguments[0] as Long).toULong() <= balanceSats }
    }

    private suspend fun stubWithdraw(result: Result<String>) {
        whenever(
            sparkRepo.withdraw(
                eq(ADDRESS),
                eq(SATS),
                anyOrNull(),
                anyOrNull(),
                any(),
                anyOrNull(),
                any(),
                any(),
                any(),
            ),
        ).thenReturn(result)
    }

    private suspend fun stubSwap() {
        whenever(swaps.isEnabled).thenReturn(true)
        whenever(swaps.route(eq(SATS), any(), any(), eq(0uL), anyOrNull())).thenReturn(Result.success(swapRoute(SATS)))
        whenever(swaps.commit("quote")).thenReturn(Result.success(swapPayment()))
    }

    private fun swapRoute(deliveredSat: ULong, address: String = ADDRESS) = PaykitRoute.Swap(
        PubkySwapRouteQuote(
            providerPubky = PROVIDER,
            quoteId = "quote",
            endpoint = PaykitEndpoint(requireNotNull(PaykitBitcoin.onchainIdentifier(address)), address),
            deliveredSat = deliveredSat,
            lockSat = deliveredSat,
            debitSat = deliveredSat + 100uL,
            serviceFeeSat = 50uL,
            providerOnchainFeeSat = 25uL,
            claimFeeSat = 25uL,
            totalFeeSat = 100uL,
            atomicity = "hold",
            validUntilUnix = 0uL,
            providersQuoted = 1u,
        ),
    )

    private fun swapPayment(debitSat: ULong = SATS + 100uL, address: String = ADDRESS) = PubkySwapRoutePayment(
        swapId = SWAP_ID,
        invoice = HOLD,
        debitSat = debitSat,
        deliveredSat = SATS,
        destinationAddress = address,
        htlcAddress = "htlc",
        timeoutBlockHeight = 0u,
        providerTakesWake = false,
    )
}
