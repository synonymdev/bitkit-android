package to.bitkit.onchain

import com.synonym.bitkitcore.OnchainBroadcastRejection
import com.synonym.bitkitcore.OnchainBroadcastState
import com.synonym.bitkitcore.OnchainRebroadcastResult
import com.synonym.bitkitcore.OnchainSendResult
import com.synonym.bitkitcore.OnchainWalletException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.serialization.json.Json
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.mockito.kotlin.any
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import to.bitkit.data.keychain.Keychain
import to.bitkit.data.keychain.requireWalletRestoreComplete
import to.bitkit.ext.runSuspendCatching
import to.bitkit.models.ActiveOnchainAttemptBackup
import to.bitkit.models.WalletScope
import to.bitkit.repositories.OnchainPreparedSender
import to.bitkit.repositories.OnchainPreparedSenderAdapter
import to.bitkit.repositories.OnchainSendAttempt
import to.bitkit.repositories.OnchainSendAttemptStore
import to.bitkit.repositories.OnchainSendCoordinator
import to.bitkit.repositories.OnchainSendEvidence
import to.bitkit.repositories.OnchainSendNotDispatchedError
import to.bitkit.repositories.OnchainTransferContext
import to.bitkit.repositories.PaykitPaymentRequestId
import to.bitkit.services.LightningService
import to.bitkit.test.BaseUnitTest
import java.io.File
import java.io.FileOutputStream
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.ExperimentalTime
import kotlin.time.Instant
import com.synonym.bitkitcore.PreparedOnchainSend as CorePrepared

/** The send journal on disk together with a send the bitkit-core wallet prepared, as `LightningRepo` joins them. */
@OptIn(ExperimentalTime::class)
class OnchainSendJournalTest : BaseUnitTest() {
    private companion object {
        val KEY = Keychain.Key.ONCHAIN_SEND_ATTEMPT.name
        val USDT_RESTORE = Keychain.Key.USDT_PENDING_BACKUP_RESTORE.name
        val PAYKIT_RESTORE = Keychain.Key.PAYKIT_PENDING_BACKUP_RESTORE.name
        val COIN = OnchainOutpoint("11".repeat(32), 0u)
        val TXID = "ab".repeat(32)
        const val ADDRESS = "bcrt1qrecipient"
    }

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val keychain = mock<Keychain>()
    private val lightningService = mock<LightningService>()
    private val wallet = FakeCoreWallet()
    private var isOpen = true
    private val coreSend by lazy {
        OnchainCoreSend(CoroutineScope(SupervisorJob() + testDispatcher), Clock.System) { null }
    }

    @Before
    fun setUp() {
        setWalletIndex(0)
    }

    private fun setWalletIndex(index: Int) {
        whenever(lightningService.currentWalletIndex).thenReturn(index)
    }

    private fun store() = OnchainSendAttemptStore(testDispatcher, keychain, lightningService, Clock.System)

    private class Journal(
        val store: OnchainSendAttemptStore,
        val attempt: OnchainSendAttempt,
        val prepared: PreparedOnchainSend,
        val core: CorePrepared,
        val file: File,
        private val keychain: Keychain,
    ) {
        var onSave: (OnchainSendAttempt) -> Unit = {}

        fun read(): OnchainSendAttempt? = file.readText().takeIf(String::isNotEmpty)?.let {
            Json.decodeFromString<OnchainSendAttempt>(it)
        }

        /** As `LightningRepo.sendOnChain` broadcasts. */
        suspend fun broadcast() =
            store.broadcastPreparedCandidate(attempt.attemptId, 0, prepared.receipt.txid) { beforeDispatch ->
                prepared.broadcast {
                    keychain.requireWalletRestoreComplete()
                    beforeDispatch()
                    keychain.requireWalletRestoreComplete()
                }
            }
    }

    private suspend fun journal(
        shop: Boolean = false,
        existing: Journal? = null,
        broadcast: suspend () -> OnchainSendResult = { OnchainSendResult.Accepted(TXID, 141uL) },
    ): Journal {
        val file = existing?.file ?: tempFolder.newFile()
        var journal: Journal? = null
        whenever(keychain.loadString(KEY, 0)).thenAnswer { file.readText().takeIf(String::isNotEmpty) }
        whenever(keychain.upsertString(eq(KEY), any(), eq(0))).doSuspendableAnswer {
            val value = it.getArgument<String>(1)
            val saved = Json.decodeFromString<OnchainSendAttempt>(value)
            if (!saved.initialDispatchAttempted) journal?.onSave?.invoke(saved)
            FileOutputStream(file).use { output ->
                output.write(value.toByteArray())
                output.fd.sync()
            }
            if (saved.initialDispatchAttempted) journal?.onSave?.invoke(saved)
        }
        whenever(keychain.delete(KEY, 0)).doSuspendableAnswer { file.writeText("") }
        val store = existing?.store ?: store()
        val attempt = store.admit(
            walletId = WalletScope.default,
            requestId = if (shop) PaykitPaymentRequestId("request", "payer") else null,
            orderId = null,
            address = ADDRESS,
            amountSats = 1_000uL,
            isMaxAmount = false,
            feeRateSatsPerVByte = 1uL,
            isTransfer = false,
            channelId = null,
            tags = emptyList(),
            beforeSendAttempt = {},
            payerIdentity = if (shop) "payer" else null,
        )
        val core = corePrepared(TXID, listOf(COIN), broadcast = broadcast)
        val prepared = coreSend.wrap(OnchainOpenWallet(wallet) { isOpen }, core, ADDRESS, deadline = null)
        store.retainPreparedReceipt(attempt.attemptId, 0, prepared.receipt, false)
        return Journal(store, attempt, prepared, core, file, keychain).also { journal = it }
    }

    @Test
    fun `a restore that begins after the dispatch marker releases the send, which was not handed over`() = test {
        for (marker in listOf(PAYKIT_RESTORE, USDT_RESTORE)) {
            val journal = journal()
            journal.onSave = { saved ->
                if (saved.initialDispatchAttempted) whenever(keychain.exists(marker)).thenReturn(true)
            }
            assertFailsWith<OnchainSendNotDispatchedError> { journal.broadcast() }
            verify(journal.core, never()).broadcast()
            verify(journal.core).cancel()
            journal.store.releaseBeforeDispatch(journal.attempt.attemptId, 0)
            assertNull(journal.store.current())
            whenever(keychain.exists(marker)).thenReturn(false)
            journal.onSave = {}
            val next = journal(existing = journal)
            assertEquals(OnchainSendOutcome.Accepted(TXID, feeSats = 141uL), next.broadcast())
        }
    }

    @Test
    fun `restore markers that cannot be read after the dispatch marker refuse the send`() = test {
        val journal = journal()
        journal.onSave = { saved ->
            if (saved.initialDispatchAttempted) {
                whenever(keychain.exists(PAYKIT_RESTORE)).thenThrow(IllegalStateException("unreadable"))
            }
        }
        assertFailsWith<OnchainSendNotDispatchedError> { journal.broadcast() }
        verify(journal.core, never()).broadcast()
        journal.store.releaseBeforeDispatch(journal.attempt.attemptId, 0)
        assertNull(journal.store.current())
    }

    @Test
    fun `a refused Shop send keeps its guard until the original proof is cleaned up`() = test {
        val journal = journal(shop = true)
        journal.onSave = { saved ->
            if (saved.initialDispatchAttempted) whenever(keychain.exists(USDT_RESTORE)).thenReturn(true)
        }
        assertFailsWith<OnchainSendNotDispatchedError> { journal.broadcast() }
        journal.store.releaseBeforeDispatch(journal.attempt.attemptId, 0)
        val pending = requireNotNull(journal.store.current())
        assertTrue(pending.preparationPending)
        assertFalse(pending.initialDispatchAttempted)
        assertTrue(pending.candidateTxids.isEmpty())
        assertFalse(journal.store.releaseInterruptedShopPreparation { false })
        assertEquals(pending, journal.store.current())
        assertTrue(
            journal.store.releaseInterruptedShopPreparation {
                assertEquals(pending, journal.read())
                true
            }
        )
        assertNull(journal.store.current())
        verify(journal.core, never()).broadcast()
    }

    @Test
    fun `a refusal that cannot be written back keeps the transaction as uncertain`() = test {
        val journal = journal()
        journal.onSave = { saved ->
            if (saved.initialDispatchAttempted) {
                whenever(keychain.exists(USDT_RESTORE)).thenReturn(true)
            } else if (saved.candidateTxids.isEmpty()) {
                error("rollback unavailable")
            }
        }
        assertTrue(runSuspendCatching { journal.broadcast() }.isFailure)
        val retained = requireNotNull(journal.read())
        assertTrue(retained.initialDispatchAttempted)
        assertEquals(listOf(TXID), retained.candidateTxids)
        assertEquals(retained, journal.store.current())
        verify(journal.core, never()).broadcast()
    }

    @Test
    fun `a wallet or a journal that changes during the dispatch marker releases no other guard`() = test {
        for (replaceWallet in listOf(false, true)) {
            setWalletIndex(0)
            isOpen = true
            whenever(keychain.exists(USDT_RESTORE)).thenReturn(false)
            val journal = journal()
            var replacement: OnchainSendAttempt? = null
            journal.onSave = { saved ->
                if (saved.initialDispatchAttempted) {
                    if (replaceWallet) {
                        setWalletIndex(1)
                        isOpen = false
                    } else {
                        replacement = saved.copy(attemptId = "another-attempt")
                        journal.file.writeText(Json.encodeToString(replacement))
                        whenever(keychain.exists(USDT_RESTORE)).thenReturn(true)
                    }
                }
            }
            assertTrue(runSuspendCatching { journal.broadcast() }.isFailure)
            verify(journal.core, never()).broadcast()
            val retained = requireNotNull(journal.read())
            assertTrue(retained.initialDispatchAttempted)
            if (replaceWallet) {
                assertEquals(journal.attempt.attemptId, retained.attemptId)
            } else {
                assertEquals(replacement, retained)
            }
        }
    }

    @Test
    fun `a transaction that was handed over before or came from a backup survives a refusal`() = test {
        for (imported in listOf(false, true)) {
            whenever(keychain.exists(USDT_RESTORE)).thenReturn(false)
            val journal = journal()
            val retained = requireNotNull(journal.read()).copy(
                initialDispatchAttempted = !imported,
                restoredFromBackup = imported,
            )
            journal.file.writeText(Json.encodeToString(retained))
            journal.onSave = { saved ->
                if (saved.initialDispatchAttempted) whenever(keychain.exists(USDT_RESTORE)).thenReturn(true)
            }
            assertTrue(runSuspendCatching { journal.broadcast() }.isFailure)
            verify(journal.core, never()).broadcast()
            assertEquals(retained.copy(initialDispatchAttempted = true), journal.read())
            assertEquals(journal.read(), store().current())
        }
    }

    @Test
    fun `a transaction the journal knows as accepted is not handed over again`() = test {
        val journal = journal()
        val outcome = OnchainSendOutcome.Accepted(TXID)
        val winner = journal.store.recordOutcome(journal.attempt.attemptId, outcome, 0)
        assertEquals(outcome, journal.broadcast())
        assertEquals(winner, journal.read())
        verify(journal.core, never()).broadcast()
    }

    @Test
    fun `an error or an unknown outcome of the wallet keeps the handed over transaction`() = test {
        for (throws in listOf(false, true)) {
            // The wallet holds the transaction it failed to hand over, so it may have been sent
            wallet.rows = listOf(coreRow(TXID, OnchainBroadcastState.UNKNOWN))
            val journal = journal {
                if (throws) throw OnchainWalletException.Connection("lost")
                OnchainSendResult.Unknown(TXID, 141uL)
            }
            val result = runSuspendCatching { journal.broadcast() }
            if (throws) {
                assertTrue(result.exceptionOrNull() is OnchainWalletException.Connection)
            } else {
                assertEquals(OnchainSendOutcome.Unknown(TXID, 141uL), result.getOrThrow())
            }
            verify(journal.core).broadcast()
            verify(journal.core, never()).cancel()
            val retained = requireNotNull(journal.read())
            assertTrue(retained.initialDispatchAttempted)
            assertEquals(listOf(TXID), retained.candidateTxids)
            assertEquals(retained, journal.store.current())
        }
    }

    @Test
    fun `an amount at a fee rate above 999 is on disk before it is handed over, and in the backup`() = test {
        sendsThroughTheJournal(isMax = false, isTransfer = false)
        sendsThroughTheJournal(isMax = false, isTransfer = false, feeRate = UInt.MAX_VALUE.toULong())
    }

    @Test
    fun `everything at a fee rate above 999 is on disk before it is handed over, and in the backup`() = test {
        sendsThroughTheJournal(isMax = true, isTransfer = false)
    }

    @Test
    fun `a transfer at a fee rate above 999 is on disk before it is handed over, and in the backup`() = test {
        sendsThroughTheJournal(isMax = true, isTransfer = true)
    }

    @Test
    fun `a dropped payment sent again through the journal keeps its versions, rate and amount`() = test {
        for (isMax in listOf(false, true)) {
            var saved: String? = null
            whenever(keychain.loadString(KEY, 0)).thenAnswer { saved }
            whenever(keychain.upsertString(eq(KEY), any(), eq(0))).doSuspendableAnswer { saved = it.getArgument(1) }
            val store = store()
            val open = OnchainOpenWallet(wallet) { isOpen }
            wallet.rows = emptyList()
            wallet.rebroadcasts.clear()
            val core = corePrepared(TXID, listOf(COIN)) { OnchainSendResult.Unknown(TXID, 141uL) }
            wallet.send = { _, _, _ -> core }
            wallet.sendAll = { _, _, _ -> core }
            val sendWallet = FakeOnchainSendWallet().apply {
                send = { address, amount, rate, _ -> coreSend.prepareSend(open, address, amount, rate, null, null) }
                sendAll = { address, rate -> coreSend.prepareSendAll(open, address, rate, null, null) }
                retry = { attempt, rate, deadline -> coreSend.prepareRetry(open, attempt, rate, deadline) }
                status = { coreSend.broadcastStatus(wallet, it) }
            }
            val sender = OnchainPreparedSenderAdapter(sendWallet)
            val coordinator = OnchainSendCoordinator(store, sender, sendWallet, testDispatcher)
            val admitted = store.admit(
                walletId = WalletScope.default,
                requestId = null,
                orderId = null,
                address = ADDRESS,
                amountSats = 1_000uL,
                isMaxAmount = isMax,
                feeRateSatsPerVByte = 3uL,
                isTransfer = false,
                channelId = null,
                tags = emptyList(),
                beforeSendAttempt = {},
            )
            coordinator.sendInitial(admitted).getOrThrow()
            val sent = requireNotNull(store().current())
            val dropped = listOf(coreRow(TXID, OnchainBroadcastState.DROPPED))
            suspend fun sendAgain(approve: () -> Unit = {}) = coordinator.retryOriginal(
                attemptId = sent.attemptId,
                walletId = sent.walletId,
                feeRateSatsPerVByte = 3uL,
                approvePrepared = { approve() },
            ) {}

            fun assertSamePayment(attempt: OnchainSendAttempt?) {
                assertEquals(listOf(TXID), attempt?.candidateTxids)
                assertEquals(mapOf(TXID to 3uL), attempt?.candidateFeeRates)
                assertEquals(mapOf(TXID to 141uL), attempt?.candidateMiningFees)
                assertEquals(1_000uL, attempt?.amountSats)
                assertEquals(listOf(COIN), attempt?.originalInputs)
            }

            // Found again while the user approved: nothing is handed over
            wallet.rows = dropped
            val found = sendAgain { wallet.rows = listOf(coreRow(TXID, OnchainBroadcastState.UNKNOWN)) }
            val error = assertIs<OnchainSendNotDispatchedError>(found.exceptionOrNull())
            assertTrue(generateSequence<Throwable>(error) { it.cause }.any { it is OnchainPaymentNoLongerDropped })
            assertEquals(emptyList(), wallet.rebroadcasts)
            assertSamePayment(store().current())
            assertEquals(true, store().current()?.blocksNextSend)

            wallet.rows = dropped
            wallet.rebroadcast = { OnchainRebroadcastResult.Refused(it, OnchainBroadcastRejection.FEE_TOO_LOW) }
            val refused = OnchainSendOutcome.Unknown(TXID, 141uL, refusal = "FEE_TOO_LOW")
            assertEquals(refused, sendAgain().getOrThrow())
            assertSamePayment(store().current())
            assertEquals(OnchainSendEvidence.Unknown, store().current()?.evidence)

            wallet.rebroadcast = {
                assertTrue(Json.decodeFromString<OnchainSendAttempt>(requireNotNull(saved)).initialDispatchAttempted)
                OnchainRebroadcastResult.Accepted(it)
            }
            assertEquals(OnchainSendOutcome.Accepted(TXID), sendAgain().getOrThrow())
            assertSamePayment(store().current())
            assertEquals(OnchainSendEvidence.Accepted, store().current()?.evidence)
            assertEquals(listOf(TXID, TXID), wallet.rebroadcasts)
            verify(core).broadcast()
        }
    }

    private suspend fun sendsThroughTheJournal(isMax: Boolean, isTransfer: Boolean, feeRate: ULong = 1_000uL) {
        var saved: String? = null
        whenever(keychain.loadString(KEY, 0)).thenAnswer { saved }
        whenever(keychain.upsertString(eq(KEY), any(), eq(0))).doSuspendableAnswer { saved = it.getArgument(1) }
        val store = store()
        val amount = if (isMax) 900uL else 1_000uL
        val core = corePrepared(TXID, listOf(COIN), amountSats = amount, feeSats = 50uL) {
            val retained = Json.decodeFromString<OnchainSendAttempt>(requireNotNull(saved))
            assertTrue(retained.initialDispatchAttempted)
            assertEquals(feeRate, retained.candidateFeeRates[TXID])
            assertEquals(amount, retained.amountSats)
            OnchainSendResult.Accepted(TXID, 50uL)
        }
        val rates = mutableListOf<ULong>()
        wallet.send = { _, satPerKwu, _ -> core.also { rates += satPerKwu } }
        wallet.sendAll = { _, satPerKwu, _ -> core.also { rates += satPerKwu } }
        val attempt = store.admit(
            walletId = WalletScope.default,
            requestId = null,
            orderId = if (isTransfer) "order-1" else null,
            address = ADDRESS,
            amountSats = 1_000uL,
            isMaxAmount = isMax,
            feeRateSatsPerVByte = feeRate,
            isTransfer = isTransfer,
            channelId = null,
            tags = listOf("original-tag"),
            transferContext = if (isTransfer) OnchainTransferContext(2_000uL, 2_000uL, 900uL, 900uL) else null,
            beforeSendAttempt = {},
        )
        val open = OnchainOpenWallet(wallet) { isOpen }
        val sender = object : OnchainPreparedSender {
            override suspend fun prepareInitial(attempt: OnchainSendAttempt) = if (attempt.isMaxAmount) {
                coreSend.prepareSendAll(open, attempt.address, attempt.feeRateSatsPerVByte, null, null)
            } else {
                coreSend.prepareSend(
                    open,
                    attempt.address,
                    attempt.amountSats,
                    attempt.feeRateSatsPerVByte,
                    null,
                    null,
                )
            }

            override suspend fun prepareRecovery(
                attempt: OnchainSendAttempt,
                feeRateSatsPerVByte: ULong,
                paymentDeadlineAt: Instant?,
            ): PreparedOnchainSend = error("unused")
        }
        val coordinator = OnchainSendCoordinator(store, sender, FakeOnchainSendWallet(), testDispatcher)

        assertEquals(OnchainSendOutcome.Accepted(TXID), coordinator.sendInitial(attempt).getOrThrow())

        assertEquals(listOf(feeRate * 250uL), rates)
        verify(core).broadcast()
        val recorded = requireNotNull(store().current())
        val wire = ActiveOnchainAttemptBackup.from(recorded, "regtest", "12".repeat(32))
        val restoredWire = Json.decodeFromString<ActiveOnchainAttemptBackup>(Json.encodeToString(wire))
        val restored = restoredWire.restored("regtest", wire.wallet.binding, WalletScope.default, 0)
        assertEquals(feeRate, restored.feeRateSatsPerVByte)
        assertEquals(mapOf(TXID to feeRate), restored.candidateFeeRates)
        // The answer of a send never had its fee: the journal and its backup keep it
        assertEquals(mapOf(TXID to 50uL), recorded.candidateMiningFees)
        assertEquals(recorded.candidateMiningFees, restored.candidateMiningFees)
        assertEquals(recorded.originalInputs, restored.originalInputs)
        assertEquals(amount, restored.amountSats)
        assertEquals(recorded.transferContext, restored.transferContext)
    }
}
