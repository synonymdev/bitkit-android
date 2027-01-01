package to.bitkit.onchain

import com.synonym.bitkitcore.OnchainActivity
import com.synonym.bitkitcore.OnchainEventTransaction
import com.synonym.bitkitcore.OnchainWalletEvent
import com.synonym.bitkitcore.OnchainWalletEventKind
import com.synonym.bitkitcore.OnchainWalletInterface
import com.synonym.bitkitcore.OnchainWalletTransaction
import com.synonym.bitkitcore.PaymentType
import com.synonym.bitkitcore.TxInput
import com.synonym.bitkitcore.TxOutput
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.mockito.kotlin.mock
import to.bitkit.data.WalletChangeStillRunning
import to.bitkit.test.BaseUnitTest
import java.io.File
import java.io.IOException
import kotlin.math.abs
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds
import kotlin.time.ExperimentalTime
import kotlin.time.Instant
import kotlin.time.TestTimeSource

@OptIn(ExperimentalTime::class, ExperimentalCoroutinesApi::class)
class OnchainEventPumpTest : BaseUnitTest() {
    private companion object {
        val TEST_TIMEOUT = 20.seconds
        const val NOW = 1_800_000_000L
        const val HOUR = 3_600L
        const val SATS = 1_000L
        const val TX = "aa11"
        const val OTHER_TX = "bb22"
        const val THIRD_TX = "cc33"
        const val CHANNEL_ID = "channel"
    }

    @get:Rule
    val folder = TemporaryFolder()

    private val clock = FixedClock(Instant.fromEpochSeconds(NOW))
    private val elapsed = TestTimeSource()
    private val store = FakeEventStore()
    private val activities = FakeEventActivities()
    private val shown = FakeShownAddresses()
    private val notices = mutableListOf<OnchainEventNotice>()
    private val listed = mutableListOf<List<OnchainListedTransaction>>()
    private val unlisted = mutableListOf<List<String>>()
    private val changes = mutableListOf<Boolean>()
    private var incomingApplied = 0

    /** What the activities had been asked when each notice was given. */
    private val callsAtNotice = mutableListOf<List<String>>()
    private var nextEventId = 1uL

    private val effects = OnchainEventEffects(
        listed = { listed += it },
        unlisted = { unlisted += it },
        notice = {
            notices += it
            callsAtNotice += activities.calls.toList()
        },
        activitiesChanged = { changes += it },
        incomingApplied = { incomingApplied++ },
    )

    /** A pump as the app has it after a restart: the same files and database, nothing in memory. */
    private fun pump() = OnchainEventPump(activities, failureStore(), shown, clock, elapsed)
        .also { it.setEffects(effects) }

    private fun failureStore() = OnchainEventFailureStore(testDispatcher) { failureFile(it) }

    private fun failureFile(walletIndex: Int = 0) = File(folder.root, "wallet$walletIndex/onchain-events/failures.json")

    private fun pumpTest(block: suspend TestScope.() -> Unit) =
        runTest(testDispatcher, timeout = TEST_TIMEOUT) { block() }

    private fun event(
        txid: String,
        kind: OnchainWalletEventKind,
        own: Boolean = false,
        history: Boolean = false,
    ) = OnchainWalletEvent(id = nextEventId++, txid = txid, own = own, history = history, kind = kind)

    private fun transaction(
        sats: Long,
        inputs: List<TxInput> = emptyList(),
        address: String = "address-of-$sats",
    ) = OnchainEventTransaction(
        amountSats = sats,
        feeSats = null,
        feeRate = null,
        address = address,
        firstSeen = (NOW - 10).toULong(),
        inputs = inputs,
        outputs = listOf(
            TxOutput(
                scriptpubkey = "script",
                scriptpubkeyType = "v0_p2wpkh",
                scriptpubkeyAddress = address,
                value = abs(sats),
                n = 0u,
            ),
        ),
    )

    private fun input(txid: String, vout: UInt) =
        TxInput(txid = txid, vout = vout, scriptsig = "", witness = emptyList(), sequence = 0u)

    private fun received(
        txid: String = TX,
        sats: Long = SATS,
        own: Boolean = false,
        history: Boolean = false,
        inputs: List<TxInput> = emptyList(),
        address: String = "address-of-$sats",
    ) = event(txid, OnchainWalletEventKind.Received(transaction(sats, inputs, address)), own, history)

    private fun confirmed(
        txid: String = TX,
        sats: Long = SATS,
        blockTime: Long = NOW - 60,
        own: Boolean = false,
        history: Boolean = false,
        inputs: List<TxInput> = emptyList(),
    ) = event(
        txid,
        OnchainWalletEventKind.Confirmed(transaction(sats, inputs), "block-$blockTime", 100u, blockTime.toULong()),
        own,
        history,
    )

    private fun replaced(txid: String, by: String, own: Boolean = false) =
        event(txid, OnchainWalletEventKind.Replaced(listOf(by)), own)

    private fun reorged(txid: String = TX) = event(txid, OnchainWalletEventKind.Reorged)

    private fun evicted(txid: String = TX, own: Boolean = false) = event(txid, OnchainWalletEventKind.Evicted, own)

    /** Stores [events] as a sync would and drains them with a new pump. */
    private suspend fun drain(vararg events: OnchainWalletEvent): OnchainEventDrainResult {
        store.pending += events
        return pump().drain(store, 0)
    }

    private fun stored(txid: String = TX): OnchainActivity = assertNotNull(activities.of(txid))

    private fun receivedNotices() = notices.filterIsInstance<OnchainEventNotice.Received>()

    // region The rule

    @Test
    fun `the rule announces a new incoming payment and nothing its lines silence`() {
        val base = OnchainEventRules.Receive(amountSats = SATS, own = false, history = false)
        val facts = OnchainEventRules.ActivityFacts()
        val silent = mapOf(
            "zero net" to base.copy(amountSats = 0),
            "payment" to base.copy(amountSats = -SATS),
            "own" to base.copy(own = true),
            "history" to base.copy(history = true),
            "before the restore" to base.copy(isBeforeRestore = true),
            "no activity" to base.copy(activity = null),
            "sent activity" to base.copy(activity = facts.copy(isReceived = false)),
            "removed" to base.copy(activity = facts.copy(doesExist = false)),
            "seen" to base.copy(activity = facts.copy(isSeen = true)),
            "transfer" to base.copy(activity = facts.copy(isTransfer = true)),
            "channel" to base.copy(activity = facts.copy(hasChannel = true)),
            "replaces announced" to base.copy(replacesAnnounced = true),
            "old block" to base.copy(blockTime = (NOW - HOUR - 1).toULong()),
            "block ahead of the clock" to base.copy(blockTime = (NOW + HOUR + 1).toULong()),
            "told by the receive screen" to base.copy(paysShownAddress = true, alreadyTold = SATS.toULong()),
        )
        val shown = base.copy(paysShownAddress = true)

        assertTrue(OnchainEventRules.announces(base, NOW))
        assertTrue(OnchainEventRules.announces(base.copy(blockTime = (NOW - HOUR).toULong()), NOW))
        assertTrue(OnchainEventRules.announces(base.copy(blockTime = (NOW + HOUR).toULong()), NOW))
        silent.forEach { (case, receive) -> assertFalse(OnchainEventRules.announces(receive, NOW), case) }
        // To a shown address only the history line changes
        assertTrue(OnchainEventRules.announces(shown.copy(history = true), NOW))
        assertTrue(OnchainEventRules.announces(shown.copy(history = true, alreadyTold = SATS.toULong() - 1uL), NOW))
        (silent - "history").forEach { (case, receive) ->
            val toShown = receive.copy(history = true, paysShownAddress = true)
            assertFalse(OnchainEventRules.announces(toShown, NOW), "$case, to a shown address")
        }
    }

    @Test
    fun `a payment from somebody else is announced once and marked seen before the notice`() = pumpTest {
        val result = drain(received())

        assertEquals(OnchainEventDrainResult(applied = 1), result)
        assertEquals(listOf<OnchainEventNotice>(OnchainEventNotice.Received(TX, SATS.toULong())), notices)
        assertNotNull(stored().seenAt)
        assertTrue("markSeen" in callsAtNotice.single())
        assertEquals(emptyList(), store.pending)
        assertEquals(1, incomingApplied)

        drain(confirmed())

        assertEquals(1, notices.size)
        assertTrue(stored().confirmed)
    }

    @Test
    fun `a payment first seen in a block under an hour old is announced`() = pumpTest {
        drain(confirmed(blockTime = NOW - HOUR + 5))

        assertEquals(listOf<OnchainEventNotice>(OnchainEventNotice.Received(TX, SATS.toULong())), notices)
    }

    @Test
    fun `a payment first seen in an older block is silent for good`() = pumpTest {
        drain(confirmed(blockTime = NOW - HOUR - 5))

        assertEquals(emptyList(), notices)
        assertNotNull(stored().seenAt)

        // The block changes without a reorg being told, and then with one
        drain(confirmed(blockTime = NOW - 30))
        drain(reorged(), confirmed(blockTime = NOW - 20))

        assertEquals(emptyList(), receivedNotices())
    }

    @Test
    fun `everything a full scan found is silent`() = pumpTest {
        drain(received(history = true), confirmed(OTHER_TX, history = true))

        assertEquals(emptyList(), notices)
        assertNull(stored().seenAt)
        assertNotNull(stored(OTHER_TX).seenAt)
    }

    @Test
    fun `a payment unconfirmed during the first scan is announced when it confirms in time`() = pumpTest {
        drain(received(history = true))
        drain(confirmed(blockTime = NOW - 60))

        assertEquals(listOf<OnchainEventNotice>(OnchainEventNotice.Received(TX, SATS.toULong())), notices)
    }

    @Test
    fun `a payment unconfirmed during the first scan stays silent when its block is old`() = pumpTest {
        drain(received(history = true))
        drain(confirmed(blockTime = NOW - 2 * HOUR))
        drain(confirmed(blockTime = NOW - 60))

        assertEquals(emptyList(), notices)
    }

    @Test
    fun `own transactions and payments out are silent`() = pumpTest {
        drain(
            received(TX, own = true),
            received(OTHER_TX, sats = -SATS),
            received(THIRD_TX, sats = 0),
            confirmed(TX, own = true),
            confirmed(OTHER_TX, sats = -SATS),
        )

        assertEquals(emptyList(), notices)
        assertEquals(PaymentType.SENT, stored(OTHER_TX).txType)
        // A payment out is never marked as seen: the mark is for incoming payments
        assertNull(stored(OTHER_TX).seenAt)
    }

    @Test
    fun `a payment the activities keep as sent is silent`() = pumpTest {
        // Half seen: the wallet knew only some of its own inputs when it stored the payment
        activities.put(activity(TX, txType = PaymentType.SENT))

        drain(received(sats = SATS), confirmed(sats = SATS))

        assertEquals(emptyList(), notices)
        assertEquals(PaymentType.SENT, stored().txType)
        assertNull(stored().seenAt)
    }

    @Test
    fun `a payment a released version announced is silent`() = pumpTest {
        activities.put(activity(TX, seenAt = 5uL))

        drain(received(), confirmed())

        assertEquals(emptyList(), notices)
        assertEquals(5uL, stored().seenAt)
    }

    @Test
    fun `a transfer and a payment of a channel are silent`() = pumpTest {
        activities.put(activity(TX, isTransfer = true))
        activities.put(activity(OTHER_TX, channelId = CHANNEL_ID))

        drain(received(TX), received(OTHER_TX))

        assertEquals(emptyList(), notices)
    }

    @Test
    fun `a withdrawal from Spending is marked as a transfer and silent`() = pumpTest {
        activities.spark = setOf(TX)

        drain(received(TX), received(OTHER_TX))

        assertTrue(stored().isTransfer)
        assertFalse(stored(OTHER_TX).isTransfer)
        assertEquals(listOf(OTHER_TX), notices.map { it.txid })
        assertEquals(1, activities.calls.count { it == "sparkWithdrawalTxids" })
    }

    @Test
    fun `a withdrawal Spark tells after its event is marked and leaves the payments`() = pumpTest {
        val pump = pump()
        store.pending += received()
        pump.drain(store, 0)
        assertEquals(1, notices.size)

        pump.markSparkWithdrawals(listOf(TX, OTHER_TX))

        assertTrue(stored().isTransfer)
        assertEquals(1, notices.size)
    }

    @Test
    fun `the close of a channel on record is marked with its channel and silent`() = pumpTest {
        activities.closed = mapOf(OnchainOutpoint("funding", 1u) to CHANNEL_ID)

        drain(
            received(TX, inputs = listOf(input("funding", 1u))),
            received(OTHER_TX, inputs = listOf(input("funding", 0u))),
        )

        assertTrue(stored().isTransfer)
        assertEquals(CHANNEL_ID, stored().channelId)
        assertFalse(stored(OTHER_TX).isTransfer)
        assertEquals(listOf(OTHER_TX), notices.map { it.txid })
        assertEquals(1, activities.calls.count { it == "closedChannelFundings" })
    }

    @Test
    fun `the close of a channel that nothing recorded stays a payment that was received`() = pumpTest {
        activities.closed = mapOf(OnchainOutpoint("other", 0u) to CHANNEL_ID)
        val pump = pump()
        store.pending += received(TX, inputs = listOf(input("funding", 0u)))
        pump.drain(store, 0)
        activities.stored[TX] = OnchainStoredTransaction(listOf(OnchainOutpoint("funding", 0u)), emptyList())

        pump.markChannelCloses()

        assertFalse(stored().isTransfer)
        assertNull(stored().channelId)
        assertEquals(listOf(TX), notices.map { it.txid })
    }

    @Test
    fun `the funding output of a close is found in either case`() = pumpTest {
        activities.closed = mapOf(OnchainOutpoint("funding", 0u) to CHANNEL_ID)
        val pump = pump()
        store.pending += listOf(received(TX, inputs = listOf(input("FUNDING", 0u))), received(OTHER_TX))
        pump.drain(store, 0)
        activities.stored[OTHER_TX] = OnchainStoredTransaction(listOf(OnchainOutpoint("FUNDING", 0u)), emptyList())

        pump.markChannelCloses()

        assertEquals(CHANNEL_ID, stored().channelId)
        assertEquals(CHANNEL_ID, stored(OTHER_TX).channelId)
    }

    @Test
    fun `what spends the funding output of a channel is its close, and a known sweep is marked by its txid`() =
        pumpTest {
            activities.closed = mapOf(OnchainOutpoint("funding", 0u) to CHANNEL_ID)
            activities.sweeps = mapOf(OTHER_TX to "swept")

            drain(received(TX, inputs = listOf(input("funding", 0u))), received(OTHER_TX))

            assertEquals(CHANNEL_ID, stored().channelId)
            assertEquals("swept", stored(OTHER_TX).channelId)
            assertTrue(stored().isTransfer && stored(OTHER_TX).isTransfer)
            assertEquals(emptyList(), notices)
        }

    @Test
    fun `a sweep or a close the app learns of after its payment was listed is marked then, and once`() = pumpTest {
        val pump = pump()
        store.pending += listOf(received(TX), received(OTHER_TX), received("later"))
        pump.drain(store, 0)
        activities.sweeps = mapOf(TX to CHANNEL_ID)
        activities.closed = mapOf(OnchainOutpoint("funding", 0u) to "closed")
        activities.stored[OTHER_TX] = OnchainStoredTransaction(
            inputs = listOf(OnchainOutpoint("funding", 0u)),
            outputs = emptyList(),
        )

        repeat(2) { pump.markChannelCloses() }

        assertEquals(CHANNEL_ID, stored().channelId)
        assertEquals("closed", stored(OTHER_TX).channelId)
        assertTrue(stored().isTransfer && stored(OTHER_TX).isTransfer)
        assertFalse(stored("later").isTransfer)
        assertEquals(1, activities.calls.count { it == "markTransfers" })
        assertEquals(1, activities.calls.count { it == "newestReceived" })
    }

    @Test
    fun `no event is applied while work that must not meet one runs`() = pumpTest {
        val pump = pump()
        store.pending += received()
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val work = launch {
            pump.whileNothingIsApplied {
                entered.complete(Unit)
                release.await()
            }
        }
        entered.await()
        val draining = launch { pump.drain(store, 0) }
        try {
            testScheduler.runCurrent()
            assertNull(activities.of(TX))
        } finally {
            release.complete(Unit)
        }
        work.join()
        draining.join()
        assertNotNull(activities.of(TX))
    }

    @Test
    fun `a payment the user deleted has no activity and is silent`() = pumpTest {
        activities.deleted = setOf(TX)

        drain(received(), confirmed())

        assertNull(activities.of(TX))
        assertEquals(emptyList(), notices)
    }

    // endregion

    // region Replaced, dropped and reorged

    @Test
    fun `the sender's fee bump of an announced payment is silent`() = pumpTest {
        drain(received(TX))
        activities.tags[TX] = setOf("rent")
        activities.put(stored().copy(contact = "contact"))

        drain(received(OTHER_TX), replaced(TX, by = OTHER_TX))

        assertEquals(
            listOf(OnchainEventNotice.Received(TX, SATS.toULong()), OnchainEventNotice.ReceivedReplaced(TX)),
            notices,
        )
        assertFalse(stored(TX).doesExist)
        assertNotNull(stored(OTHER_TX).seenAt)
        assertEquals(listOf(TX), stored(OTHER_TX).boostTxIds)
        assertEquals("contact", stored(OTHER_TX).contact)
        assertEquals(setOf("rent"), activities.tags[OTHER_TX])
        assertEquals(listOf(false, true), changes)
    }

    @Test
    fun `a fee bump that is read after the link was stored is silent too`() = pumpTest {
        drain(received(TX))
        // The replacement's first event failed after the link was written, or its block comes later
        drain(replaced(TX, by = OTHER_TX))
        activities.put(activity(OTHER_TX, boostTxIds = listOf(TX)))

        drain(received(OTHER_TX))

        assertEquals(1, receivedNotices().size)
        assertNotNull(stored(OTHER_TX).seenAt)
    }

    @Test
    fun `a replacement with another value is announced again`() = pumpTest {
        drain(received(TX))

        drain(received(OTHER_TX, sats = SATS + 1), replaced(TX, by = OTHER_TX))

        assertEquals(
            listOf(
                OnchainEventNotice.Received(TX, SATS.toULong()),
                OnchainEventNotice.ReceivedReplaced(TX),
                OnchainEventNotice.Received(OTHER_TX, (SATS + 1).toULong()),
            ),
            notices,
        )
    }

    @Test
    fun `a replacement of the same value to another address is announced, unless the old address is unknown`() =
        pumpTest {
            drain(received(TX, address = "other"))
            drain(received(OTHER_TX), replaced(TX, by = OTHER_TX))
            assertEquals(listOf(TX, OTHER_TX), receivedNotices().map { it.txid })

            listOf("", "Loading...").forEach { unknown ->
                activities.put(activity("old$unknown", value = SATS.toULong(), seenAt = 5uL, address = unknown))
                drain(received("new$unknown"), replaced("old$unknown", by = "new$unknown"))
                assertNotNull(stored("new$unknown").seenAt)
            }
            assertEquals(2, receivedNotices().size)
        }

    @Test
    fun `a replacement of a payment that was never announced is announced`() = pumpTest {
        drain(received(TX, history = true))

        drain(received(OTHER_TX), replaced(TX, by = OTHER_TX))

        assertEquals(listOf(OTHER_TX), receivedNotices().map { it.txid })
    }

    @Test
    fun `a payment of this wallet replaced by somebody else tells that it was replaced`() = pumpTest {
        drain(received(TX, sats = -SATS, own = true))

        drain(received(OTHER_TX, sats = -SATS), replaced(TX, by = OTHER_TX))

        assertEquals(listOf<OnchainEventNotice>(OnchainEventNotice.SentReplaced(TX)), notices)
    }

    @Test
    fun `the app's own fee bump tells nothing`() = pumpTest {
        drain(received(TX, sats = -SATS, own = true))

        drain(received(OTHER_TX, sats = -SATS, own = true), replaced(TX, by = OTHER_TX, own = true))

        assertEquals(emptyList(), notices)
        assertEquals(listOf(listOf(TX)), unlisted)
    }

    @Test
    fun `a dropped payment tells that it was removed and is silent when it is back`() = pumpTest {
        drain(received())

        drain(evicted())

        assertFalse(stored().doesExist)
        assertEquals(OnchainEventNotice.Removed(TX), notices.last())

        drain(received())

        assertTrue(stored().doesExist)
        assertEquals(2, notices.size)
    }

    @Test
    fun `a transaction the app dismissed tells nothing`() = pumpTest {
        drain(received(sats = -SATS, own = true))

        drain(evicted(own = true))

        assertEquals(emptyList(), notices)
    }

    @Test
    fun `a reorged payment tells that it is unconfirmed and is silent when it confirms again`() = pumpTest {
        drain(received(), confirmed())

        drain(reorged())

        assertFalse(stored().confirmed)
        assertEquals(OnchainEventNotice.Unconfirmed(TX), notices.last())

        drain(confirmed(blockTime = NOW - 5))

        assertEquals(2, notices.size)
    }

    @Test
    fun `a reorg that is over in the same read tells nothing`() = pumpTest {
        activities.put(activity(OTHER_TX, seenAt = 1uL))
        drain(received(), confirmed())

        drain(reorged(), confirmed(blockTime = NOW - 5), evicted(OTHER_TX), received(OTHER_TX))

        assertEquals(1, notices.size)
    }

    // endregion

    // region Effects

    @Test
    fun `the effects get a read's transactions in one call each`() = pumpTest {
        val addresses = listOf("address-of-$SATS")

        drain(received(TX), confirmed(OTHER_TX, history = true), evicted(THIRD_TX), reorged(TX))

        assertEquals(
            listOf(
                listOf(
                    OnchainListedTransaction(TX, isConfirmed = false, isHistory = false, addresses),
                    OnchainListedTransaction(OTHER_TX, isConfirmed = true, isHistory = true, addresses),
                ),
            ),
            listed,
        )
        assertEquals(listOf(listOf(THIRD_TX, TX)), unlisted)
        assertEquals(listOf(false), changes)
        assertEquals(1, incomingApplied)
    }

    @Test
    fun `an effect that throws does not stop the events`() = pumpTest {
        val pump = OnchainEventPump(activities, failureStore(), shown, clock, elapsed)
        pump.setEffects(
            OnchainEventEffects(
                listed = { error("listed") },
                unlisted = { error("unlisted") },
                notice = { error("notice") },
                activitiesChanged = { error("changed") },
                incomingApplied = { error("incoming") },
            ),
        )
        store.pending += listOf(received(), evicted(OTHER_TX))

        assertEquals(OnchainEventDrainResult(applied = 2), pump.drain(store, 0))

        assertEquals(emptyList(), store.pending)
        assertNotNull(stored().seenAt)
    }

    @Test
    fun `a first scan costs a fixed number of calls and not one per event`() = pumpTest {
        val events = (1..2_500).flatMap {
            listOf(received("tx$it", history = true), confirmed("tx$it", history = true))
        }

        val result = drain(*events.toTypedArray())

        assertEquals(5_000, result.applied)
        assertEquals(listOf(1_000, 1_000, 1_000, 1_000, 1_000), store.reads.filter { it > 0 })
        assertEquals(5, activities.calls.count { it == "apply" })
        assertEquals(5, activities.calls.count { it == "byTxid" })
        assertEquals(5, activities.calls.count { it == "markSeen" })
        // One write per confirmed payment that had no record: bitkit-core has no call that marks several at once
        assertEquals(2_500, activities.seenWrites)
        assertEquals(5, activities.calls.count { it == "sparkWithdrawalTxids" })
        assertEquals(emptyList(), notices)
        assertEquals(2_500, activities.byId.values.count { it.seenAt != null })
        assertEquals(1, incomingApplied)
    }

    @Test
    fun `a drain stops after its share of reads and the next one goes on`() = pumpTest {
        val total = OnchainEventPump.MAX_BATCHES * OnchainEventPump.BATCH_SIZE.toInt() + 3
        store.pending += (1..total).map { evicted("tx$it", own = true) }
        val pump = pump()

        assertEquals(total - 3, pump.drain(store, 0).applied)
        assertEquals(3, pump.drain(store, 0).applied)
        assertEquals(emptyList(), store.pending)
    }

    // endregion

    // region Death and repeats

    @Test
    fun `events that are read again change nothing and announce nothing`() = pumpTest {
        val events = arrayOf(received(TX), confirmed(TX), received(OTHER_TX), replaced(THIRD_TX, by = OTHER_TX))
        drain(*events)
        val before = activities.byId.toMap()
        val noticesBefore = notices.toList()

        drain(*events)
        drain(*events)

        assertEquals(before, activities.byId)
        assertEquals(noticesBefore, notices)
    }

    @Test
    fun `an old block's payment that is read again stays silent`() = pumpTest {
        store.beforeAcknowledge = { throw Died() }
        assertFailsWith<Died> { drain(confirmed(blockTime = NOW - 2 * HOUR)) }
        store.beforeAcknowledge = {}

        clock.instant = Instant.fromEpochSeconds(NOW + 10)
        drain()

        assertEquals(emptyList(), store.pending)
        assertEquals(emptyList(), notices)
    }

    @Test
    fun `a payment announced at its block is not announced when the block is read again`() = pumpTest {
        store.beforeAcknowledge = { throw Died() }
        assertFailsWith<Died> { drain(confirmed(blockTime = NOW - 60)) }
        store.beforeAcknowledge = {}

        drain()

        assertEquals(emptyList(), store.pending)
        assertEquals(1, notices.size)
    }

    @Test
    fun `death at any point repeats the events and never announces twice`() = pumpTest {
        val deaths = listOf(
            FakeDeath("apply", before = true),
            FakeDeath("apply", before = false),
            FakeDeath("sparkWithdrawalTxids", before = true),
            FakeDeath("markTransfers", before = false),
            FakeDeath("byTxid", before = true),
            FakeDeath("markSeen", before = true),
            // The record is written and the notice is not given: lost, never doubled
            FakeDeath("markSeen", before = false, losesReceived = true),
            FakeDeath("acknowledge", before = true),
            // The notices without a record are given after the acknowledgement: lost, never doubled
            FakeDeath("acknowledge", before = false, losesRemoved = true),
        )
        deaths.forEach { death ->
            val case = Case()
            case.activities.spark = setOf(OTHER_TX)
            val events = listOf(case.received(TX), case.received(OTHER_TX), case.evicted(THIRD_TX))
            case.activities.put(activity(THIRD_TX))
            case.store.pending += events
            case.die(death)

            assertFailsWith<Died>("$death") { case.pump().drain(case.store, 0) }
            case.revive()
            case.pump().drain(case.store, 0)

            assertEquals(emptyList(), case.store.pending, "$death")
            val announced = case.notices.filterIsInstance<OnchainEventNotice.Received>().map { it.txid }
            assertEquals(if (death.losesReceived) emptyList() else listOf(TX), announced, "$death")
            val removed = case.notices.count { it is OnchainEventNotice.Removed }
            assertEquals(if (death.losesRemoved) 0 else 1, removed, "$death")
            assertNotNull(case.activities.of(TX)?.seenAt, "$death")
            assertTrue(case.activities.of(OTHER_TX)?.isTransfer == true, "$death")
            assertFalse(case.activities.of(THIRD_TX)?.doesExist ?: true, "$death")
        }
    }

    @Test
    fun `death while events are applied one by one repeats them and never announces twice`() = pumpTest {
        val deaths = listOf(
            // The first call is the read as a whole, which fails
            FakeDeath("apply", before = true, nth = 2),
            FakeDeath("apply", before = false, nth = 2),
            FakeDeath("markSeen", before = true),
            FakeDeath("markSeen", before = false, losesReceived = true),
            FakeDeath("acknowledge", before = true),
            FakeDeath("acknowledge", before = false),
            FakeDeath("acknowledge", before = true, nth = 2),
            FakeDeath("acknowledge", before = false, nth = 2, losesRemoved = true),
        )
        deaths.forEach { death ->
            val case = Case()
            case.activities.put(activity(THIRD_TX))
            case.store.pending += listOf(case.received(TX), case.evicted(THIRD_TX))
            val failing = case.received(OTHER_TX)
            case.store.pending += failing
            case.activities.failingEvents = setOf(failing.id)
            case.die(death)

            assertFailsWith<Died>("$death") { case.pump().drain(case.store, 0) }
            case.revive()
            assertFailsWith<IllegalStateException>("$death") { case.pump().drain(case.store, 0) }

            assertEquals(listOf(failing), case.store.pending, "$death")
            val announced = case.notices.filterIsInstance<OnchainEventNotice.Received>().map { it.txid }
            assertEquals(if (death.losesReceived) emptyList() else listOf(TX), announced, "$death")
            val removed = case.notices.count { it is OnchainEventNotice.Removed }
            assertEquals(if (death.losesRemoved) 0 else 1, removed, "$death")
            assertNotNull(case.activities.of(TX)?.seenAt, "$death")
            assertFalse(case.activities.of(THIRD_TX)?.doesExist ?: true, "$death")
            assertNull(case.activities.of(OTHER_TX), "$death")
        }
    }

    @Test
    fun `a caller that is cancelled does not cut a read in two`() = pumpTest {
        val hold = Hold()
        activities.before["markSeen"] = { hold.pass() }
        store.pending += received()
        val draining = launch { pump().drain(store, 0) }
        hold.reached.await()

        val cancelling = launch(start = CoroutineStart.UNDISPATCHED) { draining.cancelAndJoin() }
        hold.release()
        cancelling.join()

        assertTrue(draining.isCancelled)
        assertEquals(emptyList(), store.pending)
        assertEquals(1, notices.size)
    }

    @Test
    fun `a notice whose record cannot be written is not given`() = pumpTest {
        activities.before["markSeen"] = { throw IOException("disk full") }

        drain(received())

        assertEquals(emptyList(), notices)
        assertNull(stored().seenAt)
        assertEquals(emptyList(), store.pending)
    }

    @Test
    fun `an activity that is gone is not announced and does not keep the others from their record`() = pumpTest {
        activities.before["markSeen"] = { activities.byId.remove("gone") }

        drain(
            confirmed("old", history = true),
            confirmed("gone", history = true),
            confirmed("older", history = true),
        )

        assertNotNull(stored("old").seenAt)
        assertNotNull(stored("older").seenAt)
        assertEquals(3, activities.seenWrites)

        drain(received("gone"))

        assertEquals(emptyList(), notices)
        assertEquals(emptyList(), store.pending)
    }

    @Test
    fun `the lists the pump cannot read do not stop the events`() = pumpTest {
        activities.before["sparkWithdrawalTxids"] = { throw IOException("spark") }
        activities.before["closedChannelFundings"] = { throw IOException("channels") }

        drain(received(inputs = listOf(input("funding", 0u))))

        assertEquals(1, notices.size)
        assertEquals(emptyList(), store.pending)
    }

    @Test
    fun `two drains at once apply each event once`() = pumpTest {
        val hold = Hold()
        activities.before["apply"] = { hold.pass() }
        store.pending += listOf(received(TX), received(OTHER_TX))
        val pump = pump()

        val drains = listOf(async { pump.drain(store, 0) }, async { pump.drain(store, 0) })
        hold.reached.await()
        activities.before.clear()
        hold.release()
        val results = drains.awaitAll()

        assertEquals(listOf(2, 0), results.map { it.applied }.sortedDescending())
        assertEquals(1, activities.calls.count { it == "apply" })
        assertEquals(2, notices.size)
    }

    @Test
    fun `whatever waits for the pump waits for one read of a drain and not for the drain`() = pumpTest {
        val read = OnchainEventPump.BATCH_SIZE.toInt()
        store.pending += (1..3 * read).map { evicted("tx$it", own = true) }
        val hold = Hold()
        val order = mutableListOf<String>()
        activities.before["apply"] = {
            order += "apply"
            if (order.size == 1) hold.pass()
        }
        val pump = pump()
        val draining = async { pump.drain(store, 0) }
        hold.reached.await()

        val forgetting = launch {
            pump.forgetFailures(0)
            order += "forgot"
        }
        val looking = launch {
            pump.hideUnlisted(store)
            order += "looked"
        }
        val other = async { pump.drain(store, 0) }
        hold.release()
        forgetting.join()
        looking.join()

        assertEquals(3 * read, draining.await().applied + other.await().applied)
        assertEquals(listOf("apply", "forgot", "looked", "apply", "apply"), order)
        assertEquals(emptyList(), store.pending)
    }

    @Test
    fun `a pump whose turn does not come within the limit forgets nothing, also not later`() = pumpTest {
        store.pending += evicted("tx", own = true)
        val hold = Hold()
        activities.before["apply"] = { hold.pass() }
        val pump = pump()
        val draining = async { pump.drain(store, 0) }
        hold.reached.await()
        val kept = OnchainEventFailures(failing = OnchainEventFailures.Failing(1uL, "tx", 1))
        failureStore().save(0, kept)

        val before = testScheduler.currentTime
        assertFailsWith<WalletChangeStillRunning> { pump.forgetFailures(0, 30.seconds) }
        assertEquals(30_000L, testScheduler.currentTime - before)

        assertEquals(kept, failureStore().load(0))
        hold.release()
        draining.await()
    }

    @Test
    fun `a payment is told before the drain waits for its next turn, and nothing after a wipe took that turn`() =
        pumpTest {
            store.pending += received()
            var turns = 0
            var toldBefore = 0

            assertFailsWith<OnchainWalletNotOpen> {
                pump().drain(store, 0) { next ->
                    if (++turns == 2) {
                        toldBefore = notices.size
                        throw OnchainWalletNotOpen()
                    }
                    next(OnchainRestoreFacts())
                }
            }

            assertEquals(1, toldBefore)
            assertEquals(1, notices.size)
        }

    @Test
    fun `a drain ends before its next read when its turn is refused, and keeps what it applied`() = pumpTest {
        val read = OnchainEventPump.BATCH_SIZE.toInt()
        store.pending += (1..2 * read).map { received("tx$it", history = true) }
        var turns = 0

        assertFailsWith<OnchainWalletNotOpen> {
            pump().drain(store, 0) { next ->
                if (++turns == 2) throw OnchainWalletNotOpen()
                next(OnchainRestoreFacts())
            }
        }

        assertEquals(read, store.pending.size)
        assertEquals(1, activities.calls.count { it == "apply" })
        assertEquals(1, incomingApplied)
    }

    @Test
    fun `a wallet that cannot be read or acknowledged throws and loses nothing`() = pumpTest {
        store.readError = IOException("stopped")
        store.pending += received()
        assertFailsWith<IOException> { pump().drain(store, 0) }
        store.readError = null
        store.beforeAcknowledge = { throw IOException("stopped") }

        assertFailsWith<IOException> { pump().drain(store, 0) }
        store.beforeAcknowledge = {}
        drain()

        assertEquals(emptyList(), store.pending)
        assertEquals(1, notices.size)
    }

    // endregion

    // region An event that fails

    @Test
    fun `an event that always fails is given up at the third drain and the rest is applied`() = pumpTest {
        val before = received(TX)
        val failing = received(OTHER_TX)
        val after = received(THIRD_TX)
        activities.failingEvents = setOf(failing.id)

        assertFailsWith<IllegalStateException> { drain(before, failing, after) }

        assertEquals(listOf(failing, after), store.pending)
        assertEquals(OnchainEventFailures.Failing(failing.id, OTHER_TX, 1), failureStore().load(0).failing)
        assertNull(activities.of(THIRD_TX))

        assertFailsWith<IllegalStateException> { drain() }
        assertEquals(2, failureStore().load(0).failing?.attempts)

        val result = drain()

        assertEquals(OnchainEventDrainResult(applied = 1, skippedTxids = listOf(OTHER_TX)), result)
        assertEquals(emptyList(), store.pending)
        assertNull(activities.of(OTHER_TX))
        assertNotNull(activities.of(THIRD_TX))
        val failures = failureStore().load(0)
        assertNull(failures.failing)
        assertEquals(listOf(failing.id to "received"), failures.skipped.map { it.id to it.kind })
        assertEquals(NOW, failures.skipped.single().at)
        assertEquals(listOf(TX, THIRD_TX), receivedNotices().map { it.txid })
    }

    @Test
    fun `a full disk gives up no event`() = pumpTest {
        activities.isDiskFull = true
        // What a full disk still takes proves nothing
        activities.apply(emptyList())
        store.pending += listOf(received(), evicted(OTHER_TX))
        repeat(OnchainEventPump.MAX_ATTEMPTS + 2) { assertFailsWith<IOException> { drain() } }

        assertEquals(OnchainEventFailures(), failureStore().load(0))
        assertFalse(failureFile().exists())
        assertEquals(2, store.pending.size)

        activities.isDiskFull = false
        assertEquals(OnchainEventDrainResult(applied = 2), drain())
    }

    @Test
    fun `an event that fails alone is counted after a write of its details`() = pumpTest {
        val failing = evicted()
        activities.failingEvents = setOf(failing.id)

        assertFailsWith<IllegalStateException> { drain(failing) }

        assertEquals(1, failureStore().load(0).failing?.attempts)
        assertEquals(1, activities.probeWrites)
    }

    @Test
    fun `an event that fails after another was applied is counted after a write of its details too`() = pumpTest {
        val before = received(TX)
        val failing = received(OTHER_TX)
        activities.failingEvents = setOf(failing.id)

        assertFailsWith<IllegalStateException> { drain(before, failing) }

        assertEquals(1, failureStore().load(0).failing?.attempts)
        assertEquals(1, activities.probeWrites)
    }

    @Test
    fun `an event applied before without a write does not let a full disk count the next one`() = pumpTest {
        activities.isDiskFull = true
        // Nothing to hide: bitkit-core looks the activity up and writes nothing, which a full disk takes
        val writesNothing = evicted(OTHER_TX)
        val failing = received(TX)
        store.pending += listOf(writesNothing, failing)

        repeat(OnchainEventPump.MAX_ATTEMPTS + 2) { assertFailsWith<IOException> { drain() } }

        assertEquals(listOf(failing), store.pending)
        assertEquals(OnchainEventFailures(), failureStore().load(0))
        assertEquals(0, activities.probeWrites)
    }

    @Test
    fun `an event is counted again after a day in one process, whatever the wall clock says`() = pumpTest {
        val failing = received()
        activities.failingEvents = setOf(failing.id)
        store.pending += failing
        val pump = pump()
        assertFailsWith<IllegalStateException> { pump.drain(store, 0) }
        elapsed += OnchainEventPump.RECOUNT_AFTER - 1.seconds
        // The wall clock is not asked: neither set ahead nor set back changes the wait
        clock.instant += OnchainEventPump.RECOUNT_AFTER + OnchainEventPump.RECOUNT_AFTER
        assertFailsWith<IllegalStateException> { pump.drain(store, 0) }
        assertEquals(1, failureStore().load(0).failing?.attempts)

        elapsed += 1.seconds
        clock.instant -= OnchainEventPump.RECOUNT_AFTER + OnchainEventPump.RECOUNT_AFTER
        assertFailsWith<IllegalStateException> { pump.drain(store, 0) }
        assertEquals(2, failureStore().load(0).failing?.attempts)

        assertFailsWith<IllegalStateException> { pump.drain(store, 0) }
        elapsed += OnchainEventPump.RECOUNT_AFTER
        val result = pump.drain(store, 0)

        assertEquals(listOf(TX), result.skippedTxids)
        assertEquals(emptyList(), store.pending)
    }

    @Test
    fun `an event is counted once for all the drains of one start of the app`() = pumpTest {
        val failing = received()
        activities.failingEvents = setOf(failing.id)
        store.pending += failing
        val pump = pump()

        repeat(OnchainEventPump.MAX_ATTEMPTS + 2) { assertFailsWith<IllegalStateException> { pump.drain(store, 0) } }

        assertEquals(1, failureStore().load(0).failing?.attempts)
        assertEquals(1, activities.probeWrites)

        // The next start counts again
        assertFailsWith<IllegalStateException> { drain() }
        assertEquals(2, failureStore().load(0).failing?.attempts)

        pump.forgetFailures(0)
        assertFailsWith<IllegalStateException> { pump.drain(store, 0) }
        assertEquals(1, failureStore().load(0).failing?.attempts)
    }

    @Test
    fun `an attempt that cannot be written down is not counted and gives nothing up`() = pumpTest {
        // A file where the folder of the failure record belongs
        val folderOfRecord = assertNotNull(failureFile().parentFile)
        folderOfRecord.parentFile?.mkdirs()
        folderOfRecord.writeText("")
        val failing = received()
        activities.failingEvents = setOf(failing.id)
        store.pending += failing

        repeat(OnchainEventPump.MAX_ATTEMPTS + 2) { assertFailsWith<IllegalStateException> { drain() } }

        assertEquals(listOf(failing), store.pending)
        assertTrue("writeDetails" in activities.calls)
    }

    @Test
    fun `an event that is applied after all is counted no more`() = pumpTest {
        val failing = received()
        activities.failingEvents = setOf(failing.id)
        assertFailsWith<IllegalStateException> { drain(failing) }
        assertFailsWith<IllegalStateException> { drain() }
        activities.failingEvents = emptySet()

        assertEquals(OnchainEventDrainResult(applied = 1), drain())

        assertEquals(OnchainEventFailures(), failureStore().load(0))
        assertFalse(failureFile().exists())
    }

    @Test
    fun `the count of one event is not taken for another`() = pumpTest {
        val first = received(TX)
        activities.failingEvents = setOf(first.id)
        assertFailsWith<IllegalStateException> { drain(first) }
        assertFailsWith<IllegalStateException> { drain() }
        // A new store numbers its events from the start: the same id, another transaction
        store.pending.clear()
        val second = OnchainWalletEvent(first.id, OTHER_TX, own = false, history = false, kind = first.kind)

        assertFailsWith<IllegalStateException> { drain(second) }

        assertEquals(OnchainEventFailures.Failing(second.id, OTHER_TX, 1), failureStore().load(0).failing)
    }

    @Test
    fun `forgetting the failures of a wallet leaves those of another`() = pumpTest {
        val failing = received()
        activities.failingEvents = setOf(failing.id)
        val pump = pump()
        store.pending += failing
        assertFailsWith<IllegalStateException> { pump.drain(store, 0) }
        assertFailsWith<IllegalStateException> { pump.drain(store, 1) }

        pump.forgetFailures(0)

        assertFalse(failureFile(0).exists())
        assertEquals(1, failureStore().load(1).failing?.attempts)
        assertFailsWith<IllegalStateException> { pump.drain(store, 0) }
        assertEquals(1, failureStore().load(0).failing?.attempts)
    }

    @Test
    fun `only the last given-up events are kept`() = pumpTest {
        val skipped = (1..OnchainEventPump.MAX_SKIPPED_KEPT).map {
            OnchainEventFailures.Skipped(it.toULong(), "tx$it", "received", NOW, "error")
        }
        failureStore().save(0, OnchainEventFailures(skipped = skipped))
        nextEventId = 1_000uL
        val failing = received()
        activities.failingEvents = setOf(failing.id)
        store.pending += failing

        repeat(OnchainEventPump.MAX_ATTEMPTS - 1) { assertFailsWith<IllegalStateException> { drain() } }
        drain()

        val kept = failureStore().load(0).skipped
        assertEquals(OnchainEventPump.MAX_SKIPPED_KEPT, kept.size)
        assertEquals(failing.id, kept.last().id)
        assertEquals(2uL, kept.first().id)
    }

    @Test
    fun `a failure file that cannot be read counts as none`() = pumpTest {
        failureFile().parentFile?.mkdirs()
        failureFile().writeText("{ not json")

        assertEquals(OnchainEventFailures(), failureStore().load(0))
    }

    // endregion

    // region Activities the store never hears of

    @Test
    fun `an unconfirmed activity the wallet does not list is hidden and nothing else of it changes`() = pumpTest {
        val unlistedActivity = activity(TX, contact = "contact", boostTxIds = listOf("parent"))
        activities.put(unlistedActivity)
        activities.tags[TX] = setOf("rent")
        activities.put(activity(OTHER_TX))
        store.listed = listOf(OTHER_TX)

        assertEquals(listOf(TX), pump().hideUnlisted(store))

        assertEquals(unlistedActivity.copy(doesExist = false), stored())
        assertEquals(setOf("rent"), activities.tags[TX])
        assertTrue(stored(OTHER_TX).doesExist)
        assertEquals(emptyList(), notices)
        assertEquals(listOf(listOf(TX)), unlisted)
        assertEquals(listOf(false), changes)
    }

    @Test
    fun `the look matches on the transaction and never on the activity's id`() = pumpTest {
        // ldk-node's id of a listed transaction, and React Native's CPFP entry under its parent's txid
        activities.put(activity(TX, id = "11aa"))
        activities.put(activity(OTHER_TX, id = THIRD_TX))
        store.listed = listOf(TX, THIRD_TX)

        assertEquals(listOf(OTHER_TX), pump().hideUnlisted(store))

        assertTrue(stored(TX).doesExist)
    }

    @Test
    fun `the look leaves what it must not judge`() = pumpTest {
        activities.put(activity("confirmed", confirmed = true))
        activities.put(activity("removed", doesExist = false))
        activities.put(activity("transfer", isTransfer = true))
        activities.put(activity("withdrawal"))
        activities.put(activity("contact-withdrawal", txType = PaymentType.SENT))
        activities.put(activity("deposit", txType = PaymentType.SENT))
        activities.put(activity("hardware", walletId = "hardware-wallet"))
        activities.put(activity("new", createdAt = NOW.toULong()))
        activities.put(activity("new-without-created", createdAt = null, timestamp = (NOW + 1).toULong()))
        activities.spark = setOf("withdrawal", "contact-withdrawal")
        activities.deposits = setOf("deposit")
        val before = activities.byId.toMap()

        assertEquals(emptyList(), pump().hideUnlisted(store))

        assertEquals(before, activities.byId)
        assertEquals(emptyList(), unlisted)
    }

    @Test
    fun `an activity that is listed later exists again`() = pumpTest {
        activities.put(activity(TX))
        pump().hideUnlisted(store)
        assertFalse(stored().doesExist)

        drain(received(history = true))

        assertTrue(stored().doesExist)
    }

    @Test
    fun `no drain runs between the read of the list and the writes`() = pumpTest {
        activities.put(activity(OTHER_TX))
        val hold = Hold()
        activities.before["unconfirmed"] = { hold.pass() }
        val pump = pump()
        val hiding = async { pump.hideUnlisted(store) }
        hold.reached.await()

        // A payment the list did not have when it was read
        store.pending += received(TX)
        val draining = async { pump.drain(store, 0) }
        assertNull(activities.of(TX))
        hold.release()

        assertEquals(listOf(OTHER_TX), hiding.await())
        draining.await()
        assertTrue(stored(TX).doesExist)
    }

    @Test
    fun `a look that fails throws and hides nothing`() = pumpTest {
        activities.put(activity(TX))
        store.listError = IOException("stopped")

        assertFailsWith<IOException> { pump().hideUnlisted(store) }

        assertTrue(stored().doesExist)
    }

    // endregion

    // region Activities as released versions stored them

    @Test
    fun `an activity with ldk-node's id keeps its id, tags, note and boost when its events come`() = pumpTest {
        val released = activity(
            TX,
            id = "11aa",
            contact = "contact",
            isBoosted = true,
            boostTxIds = listOf("parent"),
            seenAt = 7uL,
        )
        activities.put(released)
        activities.tags["11aa"] = setOf("rent")

        drain(received(history = true), confirmed(history = true, blockTime = NOW - 50))

        assertEquals(1, activities.byId.size)
        assertEquals(
            released.copy(confirmed = true, confirmTimestamp = (NOW - 50).toULong()),
            activities.byId["11aa"],
        )
        assertEquals(setOf("rent"), activities.tags["11aa"])
        assertEquals(emptyList(), notices)
    }

    @Test
    fun `an unannounced activity of a released version is announced when it confirms in time`() = pumpTest {
        activities.put(activity(TX, id = "11aa"))

        drain(received(history = true))
        drain(confirmed(blockTime = NOW - 50))

        assertEquals(listOf(TX), receivedNotices().map { it.txid })
        assertNotNull(activities.byId["11aa"]?.seenAt)
    }

    @Test
    fun `React Native's CPFP entry follows the child and its parent makes no activity`() = pumpTest {
        // The entry has the parent's txid as its id and the child's as its transaction
        val entry = activity(OTHER_TX, id = TX, isBoosted = true, seenAt = 3uL)
        activities.put(entry)

        drain(received(TX, history = true), confirmed(TX, history = true), confirmed(OTHER_TX, history = true))

        assertEquals(setOf(TX), activities.byId.keys)
        assertTrue(stored(OTHER_TX).confirmed)
        assertEquals(emptyList(), notices)
    }

    @Test
    fun `a boosted payment a released version replaced keeps its link`() = pumpTest {
        activities.put(activity(TX, id = "11aa", txType = PaymentType.SENT, doesExist = false))
        activities.put(
            activity(OTHER_TX, id = "22bb", txType = PaymentType.SENT, isBoosted = true, boostTxIds = listOf(TX)),
        )

        drain(received(OTHER_TX, sats = -SATS, own = true, history = true))

        assertEquals(listOf(TX), stored(OTHER_TX).boostTxIds)
        assertFalse(stored(TX).doesExist)
        assertEquals(emptyList(), notices)
    }

    @Test
    fun `a child that was dropped is taken out once and the lists are told once`() = pumpTest {
        activities.put(activity(TX, id = "11aa", isBoosted = true, boostTxIds = listOf(OTHER_TX)))

        val pump = pump()
        repeat(2) { pump.unmarkBoostedBy(listOf(TX to OTHER_TX)) }

        assertEquals(emptyList(), stored(TX).boostTxIds)
        assertEquals(listOf(false), changes)
    }

    // endregion

    // region A payment to an address the user was shown

    @Test
    fun `a payment to the saved or the last shown address that a full scan found is announced once`() = pumpTest {
        shown.value = OnchainShown(savedAddress = "address-of-$SATS", lastShownAddress = "address-of-700")

        drain(
            received(TX, history = true),
            confirmed(OTHER_TX, sats = 700, history = true),
            received(THIRD_TX, sats = 800, history = true),
        )
        drain(confirmed(TX), confirmed(OTHER_TX, sats = 700))

        assertEquals(listOf(OTHER_TX to 700uL, TX to SATS.toULong()), receivedNotices().map { it.txid to it.sats })
        assertNull(stored(THIRD_TX).seenAt)
    }

    @Test
    fun `an unconfirmed payment is silent for good while the scan of a restore is owed`() = pumpTest {
        drainOwingScan(received())

        assertEquals(emptyList(), notices)
        assertNotNull(stored().seenAt)

        drain(confirmed(blockTime = NOW - 60))
        assertEquals(emptyList(), notices)

        // The scan ended: the next payment is news
        drain(received(OTHER_TX))
        assertEquals(listOf(OTHER_TX), receivedNotices().map { it.txid })
    }

    @Test
    fun `it is silent also when its block or a replacement in a block comes in the same read`() = pumpTest {
        drainOwingScan(received(), confirmed())
        drainOwingScan(received(OTHER_TX), confirmed(THIRD_TX), replaced(OTHER_TX, by = THIRD_TX))

        assertEquals(emptyList(), receivedNotices())
        listOf(TX, THIRD_TX).forEach { assertNotNull(stored(it).seenAt) }
    }

    @Test
    fun `it is silent also when the events are applied one by one`() = pumpTest {
        activities.before["apply"] = {
            activities.before.clear()
            error("not all at once")
        }

        drainOwingScan(received(), confirmed())

        assertEquals(emptyList(), notices)
        assertNotNull(stored().seenAt)
    }

    @Test
    fun `a payment to a saved, last shown or told address is announced once while that scan is owed`() = pumpTest {
        val address = "address-of-$SATS"
        val sets = mapOf(
            TX to OnchainShown(savedAddress = address),
            OTHER_TX to OnchainShown(lastShownAddress = address),
            THIRD_TX to OnchainShown(told = listOf(OnchainToldReceipt(address, 0uL))),
        )
        sets.forEach { (txid, set) ->
            shown.value = set
            drainOwingScan(received(txid))
            drain(confirmed(txid))
        }

        assertEquals(sets.keys.toList(), receivedNotices().map { it.txid })
    }

    @Test
    fun `a payment first seen in a new block is announced while that scan is owed`() = pumpTest {
        drainOwingScan(confirmed())

        assertEquals(listOf(TX), receivedNotices().map { it.txid })
    }

    @Test
    fun `an unconfirmed payment the scan of a restore finds is silent for good, as is its replacement`() = pumpTest {
        drainRestored(received(history = true))
        assertNotNull(stored().seenAt)

        drainRestored(confirmed())
        assertEquals(emptyList(), notices)

        drainRestored(received(OTHER_TX, history = true))
        drainRestored(received(THIRD_TX), replaced(OTHER_TX, by = THIRD_TX))
        assertEquals(emptyList(), receivedNotices())

        drainRestored(received("other value", sats = 800), replaced(THIRD_TX, by = "other value"))
        assertEquals(listOf("other value"), receivedNotices().map { it.txid })
    }

    @Test
    fun `a replacement to the shown address of a payment that was kept silent is announced`() = pumpTest {
        shown.value = OnchainShown(savedAddress = "address-of-$SATS")
        drainOwingScan(received(TX, address = "old"))
        assertNotNull(stored().seenAt)

        drainOwingScan(received(OTHER_TX), replaced(TX, by = OTHER_TX))

        assertEquals(listOf(OTHER_TX), receivedNotices().map { it.txid })
    }

    @Test
    fun `a payment to a shown address that left the mempool untold is announced when it returns`() = pumpTest {
        shown.value = OnchainShown(savedAddress = "address-of-$SATS")
        drainOwingScan(received(), evicted())
        assertEquals(emptyList(), receivedNotices())
        assertNull(stored().seenAt)

        drainOwingScan(received())

        assertEquals(listOf(TX), receivedNotices().map { it.txid })
    }

    @Test
    fun `a silent payment is not marked while the shown addresses cannot be read, and its block decides`() = pumpTest {
        shown.value = OnchainShown(savedAddress = "address-of-$SATS")
        shown.readError = IllegalStateException("unreadable")
        drainOwingScan(received())
        assertEquals(emptyList(), notices)
        assertNull(stored().seenAt)

        shown.readError = null
        drainOwingScan(confirmed())

        assertEquals(listOf(TX), receivedNotices().map { it.txid })
    }

    private suspend fun drainOwingScan(vararg events: OnchainWalletEvent) = drainRestored(*events, isScanOwed = true)

    /** `confirmed` is in block 100, one above the tip of the restore. */
    private suspend fun drainRestored(vararg events: OnchainWalletEvent, isScanOwed: Boolean = false) {
        store.pending += events
        pump().drain(store, 0) { read -> read(OnchainRestoreFacts(historyUpTo = 99u, isScanOwed)) }
    }

    @Test
    fun `a payment from before a restore is silent whatever finds it, and a later one is announced once`() = pumpTest {
        shown.value = OnchainShown(savedAddress = "address-of-$SATS", lastShownAddress = "")
        suspend fun drainRestored(historyUpTo: UInt, vararg events: OnchainWalletEvent) {
            store.pending += events
            pump().drain(store, 0) { read -> read(OnchainRestoreFacts(historyUpTo)) }
        }

        // `confirmed` is in block 100
        listOf(false, true).forEach { drainRestored(100u, confirmed("old-$it", history = it)) }
        assertEquals(emptyList(), receivedNotices())
        listOf(false, true).forEach { assertNotNull(stored("old-$it").seenAt, "$it") }

        // Its next event finds it seen, also once the height is not known any more
        drain(confirmed("old-false"))
        assertEquals(emptyList(), receivedNotices())

        drainRestored(99u, confirmed("new"))
        drainRestored(99u, received("unconfirmed"))
        drainRestored(99u, confirmed("unconfirmed"))
        assertEquals(listOf("new", "unconfirmed"), receivedNotices().map { it.txid })
    }

    @Test
    fun `the payments of one read are told oldest first, and the one to the shown address last`() = pumpTest {
        shown.value = OnchainShown(savedAddress = "address-of-$SATS")

        drain(
            confirmed(TX, blockTime = NOW - 600),
            confirmed(OTHER_TX, sats = 700, blockTime = NOW - 60),
            confirmed(THIRD_TX, sats = 800, blockTime = NOW - 300),
        )

        assertEquals(listOf(THIRD_TX, OTHER_TX, TX), receivedNotices().map { it.txid })
    }

    @Test
    fun `an old payment to a shown address stays silent`() = pumpTest {
        shown.value = OnchainShown(savedAddress = "address-of-$SATS")

        drain(confirmed(blockTime = NOW - HOUR - 5, history = true))

        assertEquals(emptyList(), notices)
        assertNotNull(stored().seenAt)
    }

    @Test
    fun `an address the app leaves while the drain runs still counts`() = pumpTest {
        shown.value = OnchainShown(savedAddress = "address-of-$SATS")
        // The app moves on as soon as it hears of the first payment, before the pump decides
        val pump = OnchainEventPump(activities, failureStore(), shown, clock, elapsed)
        pump.setEffects(
            OnchainEventEffects(
                listed = { shown.value = OnchainShown(savedAddress = "next") },
                notice = { notices += it },
            )
        )
        // The batch fails once, so the events are applied one by one
        activities.before["apply"] = {
            activities.before.clear()
            error("not all at once")
        }
        store.pending += listOf(received(TX, history = true), received(OTHER_TX, history = true))

        pump.drain(store, 0)

        assertEquals(listOf(TX, OTHER_TX), notices.map { it.txid })
    }

    @Test
    fun `a payment the receive screen told is marked and not announced`() = pumpTest {
        shown.value = OnchainShown(told = listOf(OnchainToldReceipt("address-of-$SATS", SATS.toULong())))

        drain(received(history = true))

        assertEquals(emptyList(), notices)
        assertNotNull(stored().seenAt)

        // What was told is used up: the next payment to the address is news
        drain(confirmed(), received(OTHER_TX))

        assertEquals(listOf<OnchainEventNotice>(OnchainEventNotice.Received(OTHER_TX, SATS.toULong())), notices)
    }

    @Test
    fun `only what goes beyond the told amount is announced`() = pumpTest {
        shown.value = OnchainShown(told = listOf(OnchainToldReceipt("address-of-$SATS", SATS.toULong() - 1uL)))

        drain(received(history = true))

        assertEquals(listOf<OnchainEventNotice>(OnchainEventNotice.Received(TX, 1uL)), notices)
    }

    @Test
    fun `a payment that was told in part and is not announced is not marked`() = pumpTest {
        shown.value = OnchainShown(told = listOf(OnchainToldReceipt("address-of-$SATS", SATS.toULong() - 1uL)))

        // Not announced for another reason than what the screen told
        activities.put(activity(TX).copy(isTransfer = true))
        drain(received())

        assertEquals(emptyList(), notices)
        assertNull(stored().seenAt)
    }

    @Test
    fun `a silent payment takes its part of what was told`() = pumpTest {
        shown.value = OnchainShown(told = listOf(OnchainToldReceipt("address-of-$SATS", SATS.toULong())))

        drain(confirmed(blockTime = NOW - 2 * HOUR, history = true))
        drain(received(OTHER_TX))

        assertEquals(listOf(OTHER_TX), notices.map { it.txid })
        assertEquals(mapOf(TX to SATS.toULong(), OTHER_TX to 0uL), shown.value.told.single().taken)
    }

    @Test
    fun `an announced payment and a payment out take nothing of what was told`() = pumpTest {
        activities.put(activity(TX, seenAt = 5uL))
        shown.value = OnchainShown(told = listOf(OnchainToldReceipt("address-of-$SATS", SATS.toULong())))

        drain(confirmed(TX), received(OTHER_TX, own = true), received(THIRD_TX, sats = -SATS))

        assertEquals(mapOf(TX to 0uL), shown.value.told.single().taken)
        assertEquals(emptyList(), notices)
    }

    @Test
    fun `a payment the screen tells first is told once`() = pumpTest {
        assertEquals(SATS.toULong(), pump().tellShown("address-of-$SATS", SATS.toULong()))
        assertEquals(0uL, pump().tellShown("address-of-$SATS", SATS.toULong()))

        drain(received(history = true), confirmed(history = true))

        assertEquals(emptyList(), notices)
        assertEquals(0uL, pump().tellShown("address-of-$SATS", SATS.toULong()))
        // The second payment to the address is told in full, by whoever hears of it first
        drain(received(OTHER_TX))
        assertEquals(listOf(OTHER_TX to SATS.toULong()), receivedNotices().map { it.txid to it.sats })
    }

    @Test
    fun `a payment told during a long sync is not announced when that sync lists it`() = pumpTest {
        assertEquals(SATS.toULong(), pump().tellShown("address-of-$SATS", SATS.toULong()))

        drain(received())
        drain(confirmed())

        assertEquals(emptyList(), notices)
        assertNotNull(stored().seenAt)
    }

    @Test
    fun `a payment the pump announced first is not told by the screen`() = pumpTest {
        shown.value = OnchainShown(savedAddress = "address-of-$SATS")
        drain(received(history = true))
        assertEquals(1, notices.size)

        assertEquals(0uL, pump().tellShown("address-of-$SATS", SATS.toULong()))

        assertEquals(emptyList(), shown.value.told)
        // The second payment is told by the screen in full, and the first one's block leaves that alone
        assertEquals(SATS.toULong(), pump().tellShown("address-of-$SATS", 2uL * SATS.toULong()))
        drain(confirmed(TX), received(OTHER_TX))
        assertEquals(1, notices.size)
        assertNotNull(stored(OTHER_TX).seenAt)
    }

    @Test
    fun `the screen waits for the read that announces the payment`() = pumpTest {
        val pump = pump()
        val telling = CompletableDeferred<ULong>()
        shown.value = OnchainShown(savedAddress = "address-of-$SATS")
        // The screen read the balance before the payment is listed, and tells while the pump is about to
        activities.before["apply"] = {
            activities.before.clear()
            CoroutineScope(testDispatcher).launch {
                telling.complete(pump.tellShown("address-of-$SATS", SATS.toULong()))
            }
        }
        store.pending += received(history = true)

        pump.drain(store, 0)

        assertEquals(0uL, telling.await())
        assertEquals(1, notices.size)
    }

    @Test
    fun `what cannot be stored is not told by the screen`() = pumpTest {
        shown.writeError = IllegalStateException("disk full")

        assertEquals(0uL, pump().tellShown("address-of-$SATS", SATS.toULong()))
    }

    @Test
    fun `a told payment that is read again after a death takes nothing twice`() = pumpTest {
        shown.value = OnchainShown(told = listOf(OnchainToldReceipt("address-of-$SATS", SATS.toULong())))
        activities.before["markSeen"] = { throw Died() }
        store.pending += received(history = true)
        assertFailsWith<Died> { pump().drain(store, 0) }
        activities.before.clear()

        pump().drain(store, 0)

        assertEquals(emptyList(), notices)
        assertNotNull(stored().seenAt)
        assertEquals(mapOf(TX to SATS.toULong()), shown.value.told.single().taken)
    }

    @Test
    fun `what was told that cannot be written announces and marks nothing`() = pumpTest {
        shown.value = OnchainShown(told = listOf(OnchainToldReceipt("address-of-$SATS", SATS.toULong())))
        shown.writeError = IllegalStateException("disk full")

        drain(received(history = true))

        assertEquals(emptyList(), notices)
        assertNull(stored().seenAt)
        assertEquals(emptyList(), store.pending)
    }

    @Test
    fun `shown addresses that cannot be read stop no event and no announcement`() = pumpTest {
        shown.readError = IllegalStateException("unreadable")

        drain(received(TX), received(OTHER_TX, history = true))

        assertEquals(listOf(TX), notices.map { it.txid })
        assertEquals(emptyList(), store.pending)
    }

    // endregion

    /** One run of the test of deaths, with fakes of its own. */
    private inner class Case {
        val store = FakeEventStore()
        val activities = FakeEventActivities()
        val notices = mutableListOf<OnchainEventNotice>()
        private var nextId = 1uL
        private val files = folder.newFolder()

        fun pump() = OnchainEventPump(
            activities,
            OnchainEventFailureStore(testDispatcher) { File(files, "failures.json") },
            shown,
            clock,
            elapsed,
        ).also { it.setEffects(OnchainEventEffects(notice = { notice -> notices += notice })) }

        fun received(txid: String) =
            OnchainWalletEvent(nextId++, txid, false, false, OnchainWalletEventKind.Received(transaction(SATS)))

        fun evicted(txid: String) = OnchainWalletEvent(nextId++, txid, false, false, OnchainWalletEventKind.Evicted)

        fun die(death: FakeDeath) {
            var times = 0
            val dying: suspend () -> Unit = { if (++times == death.nth) throw Died() }
            when {
                death.call == "acknowledge" && death.before -> store.beforeAcknowledge = dying
                death.call == "acknowledge" -> store.afterAcknowledge = dying
                death.before -> activities.before[death.call] = dying
                else -> activities.after[death.call] = dying
            }
        }

        fun revive() {
            store.beforeAcknowledge = {}
            store.afterAcknowledge = {}
            activities.before.clear()
            activities.after.clear()
        }
    }
}

private const val FAKE_WALLET_ID = "wallet0"
private const val FAKE_NOW = 1_800_000_000uL

/** An on-chain activity as a released version left it: unconfirmed, incoming, made an hour ago, not announced. */
private fun activity(
    txid: String,
    id: String = txid,
    walletId: String = FAKE_WALLET_ID,
    txType: PaymentType = PaymentType.RECEIVED,
    value: ULong = 1_000uL,
    confirmed: Boolean = false,
    timestamp: ULong = FAKE_NOW - 3_600uL,
    isBoosted: Boolean = false,
    boostTxIds: List<String> = emptyList(),
    isTransfer: Boolean = false,
    doesExist: Boolean = true,
    channelId: String? = null,
    contact: String? = null,
    createdAt: ULong? = FAKE_NOW - 3_600uL,
    seenAt: ULong? = null,
    address: String = "address",
) = OnchainActivity(
    walletId = walletId,
    id = id,
    txType = txType,
    txId = txid,
    value = value,
    fee = 0uL,
    feeRate = 1uL,
    address = address,
    confirmed = confirmed,
    timestamp = timestamp,
    isBoosted = isBoosted,
    boostTxIds = boostTxIds,
    isTransfer = isTransfer,
    doesExist = doesExist,
    confirmTimestamp = null,
    channelId = channelId,
    transferTxId = null,
    contact = contact,
    createdAt = createdAt,
    updatedAt = null,
    seenAt = seenAt,
)

/** Thrown where a test lets the process die. Nothing in the pump catches it, as nothing runs after a death. */
private class Died : CancellationException("died")

/**
 * Where a process dies: before or after the [nth] time of the named call of the activities, or of the
 * acknowledgement, and which notice is lost with it.
 */
private data class FakeDeath(
    val call: String,
    val before: Boolean,
    val losesReceived: Boolean = false,
    val losesRemoved: Boolean = false,
    val nth: Int = 1,
)

@OptIn(ExperimentalTime::class)
private class FixedClock(var instant: Instant) : Clock {
    override fun now(): Instant = instant
}

/** The shown addresses as the cache keeps them. */
internal class FakeShownAddresses : OnchainShownAddresses {
    var value = OnchainShown()
    var readError: Throwable? = null
    var writeError: Throwable? = null

    override suspend fun shown(): OnchainShown {
        readError?.let { throw it }
        return value
    }

    override suspend fun setLastShown(address: String) = error("not the pump's")

    override suspend fun tell(address: String, sats: ULong, listed: List<OnchainPaidActivity>): ULong {
        writeError?.let { throw it }
        val before = value.told.find { it.address == address } ?: OnchainToldReceipt(address)
        val after = before.tell(sats, listed)
        if (after == before) return 0uL
        value = value.copy(told = value.told.filter { it.address != address } + after)
        return after.sats - before.sats
    }

    override suspend fun takeTold(paid: Map<String, OnchainPaidActivity>): ULong {
        writeError?.let { throw it }
        val before = value.told
        value = value.copy(told = before.map { told -> paid[told.address]?.let(told::take) ?: told })
        return before.sumOf { told -> paid[told.address]?.let(told::known) ?: 0uL }
    }
}

/** The events and transactions of a wallet store. Every other call of the wallet is not expected. */
internal class FakeEventStore(
    unused: OnchainWalletInterface = mock(),
) : OnchainWalletInterface by unused {
    val pending = mutableListOf<OnchainWalletEvent>()
    val reads = mutableListOf<Int>()
    var listed = emptyList<String>()
    var readError: Throwable? = null
    var listError: Throwable? = null
    var beforeAcknowledge: suspend () -> Unit = {}
    var afterAcknowledge: suspend () -> Unit = {}

    override suspend fun listPendingEvents(limit: UInt): List<OnchainWalletEvent> {
        readError?.let { throw it }
        return pending.take(limit.toInt()).also { reads += it.size }
    }

    override suspend fun acknowledgeEvents(upToId: ULong) {
        beforeAcknowledge()
        pending.removeAll { it.id <= upToId }
        afterAcknowledge()
    }

    override suspend fun listTransactions(): List<OnchainWalletTransaction> {
        listError?.let { throw it }
        return listed.map {
            OnchainWalletTransaction(
                txid = it,
                amountSats = 1_000,
                feeSats = null,
                isConfirmed = false,
                confirmationHeight = null,
                confirmationBlockHash = null,
                confirmationTime = null,
                firstSeen = null,
                lastSeen = null,
            )
        }
    }
}

/**
 * The activity database with what bitkit-core's `applyOnchainWalletEvents` does to it, as far as the pump depends on
 * it: an activity is found by its txid whatever its id, a new one has its txid as id, and what the app stored on an
 * activity stays. One call is one transaction: an event that fails leaves the call's other events unapplied.
 */
internal class FakeEventActivities : OnchainEventActivities {
    override val walletId = FAKE_WALLET_ID
    val byId = linkedMapOf<String, OnchainActivity>()
    val tags = mutableMapOf<String, Set<String>>()
    val calls = mutableListOf<String>()
    val before = mutableMapOf<String, suspend () -> Unit>()
    val after = mutableMapOf<String, suspend () -> Unit>()
    var failingEvents = emptySet<ULong>()

    /** As bitkit-core's database on a full disk: every write fails, and an apply of no events succeeds. */
    var isDiskFull = false

    /** How often the details row of a transaction was written to see whether the database takes a write. */
    var probeWrites = 0

    /** Writes of `seenAt`: bitkit-core takes one call, and one commit, per activity. */
    var seenWrites = 0
    var deleted = emptySet<String>()
    var spark = emptySet<String>()
    var deposits = emptySet<String>()
    var closed = emptyMap<OnchainOutpoint, String>()
    var sweeps = emptyMap<String, String>()
    val stored = mutableMapOf<String, OnchainStoredTransaction>()

    fun of(txid: String): OnchainActivity? = byId.values.firstOrNull { it.txId == txid }

    fun put(activity: OnchainActivity) {
        byId[activity.id] = activity
    }

    private suspend inline fun <T> call(name: String, block: () -> T): T {
        calls += name
        before[name]?.invoke()
        return block().also { after[name]?.invoke() }
    }

    override suspend fun apply(events: List<OnchainWalletEvent>) = call("apply") {
        if (isDiskFull && events.any(::writes)) throw IOException("disk full")
        events.firstOrNull { it.id in failingEvents }?.let { error("event ${it.id} cannot be applied") }
        events.forEach(::applyOne)
        // The app's own part of the call: an activity the user deleted is deleted again
        deleted.forEach { byId.remove(it) }
    }

    override suspend fun unmarkBoostedBy(links: List<Pair<String, String>>): Boolean = links.any { (parent, child) ->
        val marked = of(parent)?.takeIf { child in it.boostTxIds } ?: return@any false
        put(marked.copy(boostTxIds = marked.boostTxIds - child))
        true
    }

    override suspend fun paidTo(address: String) = byId.values
        .filter { it.txType == PaymentType.RECEIVED && it.doesExist && address == "address-of-${it.value}" }
        .map { OnchainPaidActivity(it.txId, it.value, isSeen = it.seenAt != null) }

    // A row that is stored is written again; one that is not is written and deleted
    override suspend fun writeDetails(event: OnchainWalletEvent) {
        call("writeDetails") {
            if (isDiskFull) throw IOException("disk full")
            probeWrites++
        }
    }

    // bitkit-core writes nothing for an event that lists no transaction and has no activity
    private fun writes(event: OnchainWalletEvent) = of(event.txid) != null ||
        event.kind is OnchainWalletEventKind.Received || event.kind is OnchainWalletEventKind.Confirmed

    private fun applyOne(event: OnchainWalletEvent) {
        val stored = of(event.txid)
        when (val kind = event.kind) {
            is OnchainWalletEventKind.Received -> found(event, kind.transaction, stored, blockTime = null)
            is OnchainWalletEventKind.Confirmed -> found(event, kind.transaction, stored, kind.blockTime)
            is OnchainWalletEventKind.Replaced -> if (stored != null) replace(stored, kind.conflicts)
            OnchainWalletEventKind.Reorged -> stored?.let { put(it.copy(confirmed = false, confirmTimestamp = null)) }
            OnchainWalletEventKind.Evicted -> stored?.let { put(it.copy(doesExist = false)) }
        }
    }

    private fun found(
        event: OnchainWalletEvent,
        transaction: OnchainEventTransaction,
        stored: OnchainActivity?,
        blockTime: ULong?,
    ) {
        // The parent of a CPFP entry of React Native: the entry has this txid as its id and follows the child
        if (stored == null && event.txid in byId) return
        val activity = stored ?: activity(
            txid = event.txid,
            txType = if (transaction.amountSats > 0) PaymentType.RECEIVED else PaymentType.SENT,
            value = abs(transaction.amountSats).toULong(),
            timestamp = transaction.firstSeen,
            createdAt = FAKE_NOW,
            address = transaction.address.orEmpty(),
        )
        put(
            activity.copy(
                doesExist = true,
                confirmed = blockTime != null || activity.confirmed,
                confirmTimestamp = blockTime ?: activity.confirmTimestamp,
            ),
        )
    }

    private fun replace(old: OnchainActivity, conflicts: List<String>) {
        put(old.copy(doesExist = false))
        conflicts.mapNotNull(::of).forEach {
            put(it.copy(boostTxIds = (it.boostTxIds + old.txId).distinct(), contact = it.contact ?: old.contact))
            tags[it.id] = tags[it.id].orEmpty() + tags[old.id].orEmpty()
        }
    }

    override suspend fun byTxid(txids: Collection<String>): Map<String, OnchainActivity> = call("byTxid") {
        txids.mapNotNull { txid -> of(txid)?.let { txid to it } }.toMap()
    }

    // bitkit-core fails for an id that is gone and for a disk that is full: neither is marked, the others are
    override suspend fun markSeen(activities: List<OnchainActivity>): Set<String> = call("markSeen") {
        activities.mapNotNullTo(mutableSetOf()) { activity ->
            seenWrites++
            byId[activity.id]?.takeIf { !isDiskFull }?.let {
                put(it.copy(seenAt = FAKE_NOW))
                it.id
            }
        }
    }

    override suspend fun markTransfers(channelIdByTxid: Map<String, String?>) = call("markTransfers") {
        channelIdByTxid.forEach { (txid, channelId) ->
            of(txid)?.takeIf { it.txType == PaymentType.RECEIVED }
                ?.let { put(it.copy(isTransfer = true, channelId = it.channelId ?: channelId)) }
        }
    }

    override suspend fun closedChannelFundings() = call("closedChannelFundings") { closed }

    override suspend fun sweepChannels() = call("sweepChannels") { sweeps }

    override suspend fun newestReceived() = call("newestReceived") {
        byId.values.filter { it.txType == PaymentType.RECEIVED }
    }

    override suspend fun storedTransaction(txid: String) = stored[txid]

    override suspend fun sparkWithdrawalTxids() = call("sparkWithdrawalTxids") { spark }

    override suspend fun sparkDepositTxids() = call("sparkDepositTxids") { deposits }

    override suspend fun unconfirmed() = call("unconfirmed") {
        byId.values.filter { it.walletId == walletId && !it.confirmed && it.doesExist }
    }

    override suspend fun markRemoved(activities: List<OnchainActivity>) = call("markRemoved") {
        activities.mapNotNull { activity ->
            byId[activity.id]?.takeIf { !it.confirmed && it.doesExist }?.let {
                put(it.copy(doesExist = false))
                it.txId
            }
        }
    }
}
