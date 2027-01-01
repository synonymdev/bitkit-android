package to.bitkit.onchain

import com.synonym.bitkitcore.AddressType
import com.synonym.bitkitcore.OnchainEventTransaction
import com.synonym.bitkitcore.OnchainWalletEvent
import com.synonym.bitkitcore.OnchainWalletEventKind
import com.synonym.bitkitcore.TxOutput
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.mockito.kotlin.any
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.inOrder
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import to.bitkit.data.CacheStore
import to.bitkit.data.SettingsStore
import to.bitkit.domain.commands.NotifyPaymentReceivedHandler
import to.bitkit.domain.commands.ReceivedNotificationContent
import to.bitkit.domain.commands.ReceivedNotifier
import to.bitkit.models.NotificationDetails
import to.bitkit.repositories.ActivityRepo
import to.bitkit.repositories.LightningRepo
import to.bitkit.repositories.PaykitPaymentProofRepo
import to.bitkit.repositories.PaykitReceiptRepo
import to.bitkit.repositories.PrivatePaykitRepo
import to.bitkit.repositories.WalletRepo
import to.bitkit.services.AppForeground
import to.bitkit.test.BaseUnitTest
import java.io.File
import kotlin.random.Random
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds
import kotlin.time.ExperimentalTime
import kotlin.time.TestTimeSource

/** What the rest of the app does when the on-chain wallet's transactions change, and that nothing waits for it. */
@OptIn(ExperimentalTime::class, ExperimentalCoroutinesApi::class)
class OnchainEffectsRouterTest : BaseUnitTest(StandardTestDispatcher()) {
    private companion object {
        val LOOK_TIMEOUT = 20.seconds
        val NOTIFICATION = NotificationDetails("Payment Received", "amount")
    }

    @get:Rule(order = 1)
    val folder = TemporaryFolder()

    private val calls = mutableListOf<String>()
    private val lightningRepo = mock<LightningRepo>()
    private val walletRepo = mock<WalletRepo>()
    private val activityRepo = mock<ActivityRepo>()
    private val privatePaykitRepo = mock<PrivatePaykitRepo>()
    private val receiptRepo = mock<PaykitReceiptRepo>()
    private val proofRepo = mock<PaykitPaymentProofRepo>()
    private val notifier = mock<ReceivedNotifier>()
    private val cacheStore = mock<CacheStore>()
    private val settingsStore = mock<SettingsStore> { on { isPaykitEnabled } doReturn flowOf(true) }
    private val content = mock<ReceivedNotificationContent>()
    private val foreground = AppForeground()
    private val rounds = MutableSharedFlow<Unit>()
    private val starter = mock<OnchainWalletStarter> { on { rounds } doReturn this@OnchainEffectsRouterTest.rounds }
    private lateinit var sut: OnchainEffectsRouter

    @Before
    fun setUp() {
        whenever { lightningRepo.settleAfterWalletChange() }.doSuspendableAnswer { calls += "settle" }
        whenever { lightningRepo.invalidatePaidReceiveAddress(any()) }.thenReturn(null)
        whenever { lightningRepo.monitorTypesOfReturnedCoins() }.thenReturn(emptyMap())
        whenever { lightningRepo.typesToTell() }.thenReturn(emptySet())
        whenever { walletRepo.syncBalances() }.doSuspendableAnswer { calls += "balance" }
        whenever { walletRepo.replacePaidReceiveAddress(any()) }.doSuspendableAnswer {
            calls += "replace ${it.getArgument<String>(0)}"
            Result.success(Unit)
        }
        whenever { activityRepo.backfillPaykitContacts() }.doSuspendableAnswer {
            calls += "contacts"
            Result.success(Unit)
        }
        whenever { activityRepo.attachPaykitContact(any()) }.thenReturn(Result.success(Unit))
        whenever { privatePaykitRepo.handleOnchainActivity(any()) }.doSuspendableAnswer {
            calls += "paykit ${it.getArgument<Collection<String>>(0)}"
            Result.success(Unit)
        }
        whenever { receiptRepo.reconcile() }.doSuspendableAnswer {
            calls += "receipts"
            Result.success(Unit)
        }
        whenever { proofRepo.endConfirmedCancel() }.thenReturn(false)
        whenever { proofRepo.reconcile() }.doSuspendableAnswer { calls += "proofs" }
        whenever { content.build(any()) }.thenReturn(NOTIFICATION)
        foreground.set(true)
        val handler = NotifyPaymentReceivedHandler(
            ioDispatcher = testDispatcher,
            activityRepo = activityRepo,
            receivedNotificationContent = content,
        )
        sut = OnchainEffectsRouter(
            bgDispatcher = testDispatcher,
            lightningRepo = { lightningRepo },
            walletRepo = { walletRepo },
            activityRepo = { activityRepo },
            privatePaykitRepo = { privatePaykitRepo },
            paykitReceiptRepo = { receiptRepo },
            paykitPaymentProofRepo = { proofRepo },
            receivedHandler = { handler },
            receivedNotifier = notifier,
            cacheStore = cacheStore,
            settingsStore = settingsStore,
            appForeground = foreground,
            starter = starter,
        )
    }

    private fun listed(
        txid: String,
        address: String = "to-$txid",
        isConfirmed: Boolean = false,
        isHistory: Boolean = false,
    ) = OnchainListedTransaction(txid, isConfirmed, isHistory, listOf(address))

    private fun TestScope.finish() {
        advanceTimeBy(5.seconds)
        runCurrent()
    }

    private fun TestScope.collectNotices(): List<OnchainEventNotice> {
        val notices = mutableListOf<OnchainEventNotice>()
        backgroundScope.launch { sut.notices.collect { notices += it } }
        return notices
    }

    @Test
    fun `a thousand events of a drain cost one settle, one balance and one reconcile`() = test {
        repeat(1_000) {
            sut.effects.listed(listOf(listed("tx$it", isHistory = true)))
            sut.effects.activitiesChanged(false)
        }
        sut.effects.incomingApplied()
        assertEquals(emptyList(), calls)
        finish()

        assertEquals(listOf("balance", "contacts", "paykit []", "proofs", "receipts", "settle"), calls.sorted())
        verify(activityRepo, times(1_000)).onOnchainActivitiesWritten(false)
    }

    @Test
    fun `a sync or a scan that ended costs one of each work, together with the events of its drain`() = test {
        runCurrent()
        rounds.emit(Unit)
        finish()
        assertEquals(listOf("balance", "paykit []", "settle"), calls.sorted())

        calls.clear()
        sut.effects.listed(listOf(listed("tx1", isHistory = true)))
        rounds.emit(Unit)
        finish()
        assertEquals(listOf("balance", "paykit []", "settle"), calls.sorted())
    }

    @Test
    fun `an address type that a sync turned on again is told, and waits for the screen in the background`() = test {
        whenever(lightningRepo.monitorTypesOfReturnedCoins()).thenReturn(mapOf(AddressType.P2TR to "tx1"), emptyMap())
        foreground.set(false)
        runCurrent()
        rounds.emit(Unit)
        finish()
        rounds.emit(Unit)
        finish()

        val notices = collectNotices()
        runCurrent()
        assertEquals(listOf<OnchainEventNotice>(OnchainEventNotice.AddressTypeOn("tx1", AddressType.P2TR)), notices)
    }

    @Test
    fun `each sync asks whether a cancel that waits is in a block`() = test {
        runCurrent()
        rounds.emit(Unit)
        finish()
        verify(proofRepo).endConfirmedCancel()
    }

    @Test
    fun `the types a look turned on are told once, after those of dropped payments`() = test(LOOK_TIMEOUT) {
        val types = setOf(AddressType.P2TR, AddressType.P2PKH)
        whenever(lightningRepo.monitorTypesOfReturnedCoins()).thenThrow(IllegalStateException("store"))
        whenever(lightningRepo.typesToTell()).thenReturn(types)
        val notices = collectNotices()
        runCurrent()
        repeat(2) {
            rounds.emit(Unit)
            finish()
        }

        assertEquals(listOf<OnchainEventNotice>(OnchainEventNotice.AddressTypesFound(types)), notices)
        inOrder(lightningRepo) {
            verify(lightningRepo).monitorTypesOfReturnedCoins()
            verify(lightningRepo).endTypeLook()
            verify(lightningRepo).typesToTell()
        }
    }

    @Test
    fun `events that keep coming do not put the work off for ever`() = test {
        repeat(50) {
            sut.effects.listed(listOf(listed("tx$it", isHistory = true)))
            advanceTimeBy(OnchainEffectsRouter.QUIET / 2)
        }
        runCurrent()

        assertTrue(calls.count { it == "settle" } in 2..4, "$calls")
    }

    @Test
    fun `what left the list asks for the used contact addresses once per drain, together with history`() = test {
        sut.effects.unlisted(listOf("tx1"))
        sut.effects.unlisted(listOf("tx2"))
        sut.effects.listed(listOf(listed("tx3", isHistory = true)))
        finish()

        assertEquals(listOf("balance", "paykit []", "settle"), calls.sorted())
    }

    @Test
    fun `a payment that left the list alone still refreshes the balance`() = test {
        sut.effects.unlisted(listOf("tx1"))
        finish()
        assertTrue("balance" in calls)
    }

    @Test
    fun `a new payment replaces the contact's address it paid, also from a block, and history does not`() = test {
        sut.effects.listed(listOf(listed("tx1"), listed("tx2", isConfirmed = true), listed("tx3", isHistory = true)))
        finish()
        assertEquals(
            listOf("paykit []", "paykit [to-tx1, to-tx2]"),
            calls.filter { it.startsWith("paykit") }.sorted(),
        )

        calls.clear()
        sut.effects.listed(listOf(listed("tx4", isConfirmed = true)))
        finish()
        assertEquals(listOf("paykit [to-tx4]"), calls.filter { it.startsWith("paykit") })
    }

    @Test
    fun `a payment to the shown address brings the next one, also when a scan or a block told it`() = test {
        whenever { lightningRepo.invalidatePaidReceiveAddress(any()) }.thenAnswer {
            "shown".takeIf { shown -> shown in it.getArgument<Collection<String>>(0) }
        }
        val seen = mutableListOf<List<OnchainListedTransaction>>()
        backgroundScope.launch { sut.listed.collect { seen += it } }
        runCurrent()

        sut.effects.listed(listOf(listed("tx1", "other")))
        finish()
        assertFalse(calls.any { it.startsWith("replace") })

        sut.effects.listed(listOf(listed("tx2", "shown", isConfirmed = true, isHistory = true)))
        finish()
        assertEquals(1, calls.count { it == "replace shown" })
        assertEquals(listOf("tx1", "tx2"), seen.flatten().map { it.txid })
    }

    @Test
    fun `without Paykit nothing is reconciled`() = test {
        whenever(settingsStore.isPaykitEnabled).thenReturn(flowOf(false))
        sut.effects.activitiesChanged(true)
        finish()
        assertEquals(emptyList(), calls)
        verify(activityRepo).onOnchainActivitiesWritten(true)
    }

    @Test
    fun `a drain ends while a broadcast holds the send attempts, and the settle runs after it`() = test {
        val attempts = Mutex()
        whenever { lightningRepo.settleAfterWalletChange() }.doSuspendableAnswer {
            attempts.withLock { calls += "settle" }
        }
        // Stubbing again runs the answer from before
        calls.clear()
        val broadcast = Hold()
        val send = async { attempts.withLock { broadcast.pass() } }
        broadcast.reached.await()
        val store = FakeEventStore()
        val pump = OnchainEventPump(
            FakeEventActivities(),
            OnchainEventFailureStore(testDispatcher) { File(folder.root, "failures.json") },
            FakeShownAddresses(),
            Clock.System,
            TestTimeSource(),
        ).also { it.setEffects(sut.effects) }
        val notices = collectNotices()

        store.pending += received(1uL, "tx1")
        assertEquals(1, pump.drain(store, 0).applied)
        finish()
        // Neither the next drain nor what else follows from this one waits for the send
        store.pending += received(2uL, "tx2")
        assertEquals(1, pump.drain(store, 0).applied)
        finish()
        assertEquals(listOf("tx1", "tx2"), notices.map { it.txid })
        assertEquals(2, calls.count { it == "balance" })
        assertFalse("settle" in calls)

        broadcast.release()
        send.await()
        finish()
        assertTrue(calls.count { it == "settle" } in 1..2)
    }

    @Test
    fun `work that fails is done again for the next drain`() = test {
        whenever { walletRepo.syncBalances() }.doSuspendableAnswer {
            calls += "balance"
            error("no balance")
        }
        // Stubbing again runs the answer from before
        calls.clear()
        repeat(2) {
            sut.effects.unlisted(listOf("tx$it"))
            finish()
        }
        assertEquals(2, calls.count { it == "balance" })
        assertEquals(2, calls.count { it == "settle" })
    }

    @Test
    fun `a received payment off the screen is a system notification and a sheet for the return`() = test {
        foreground.set(false)
        val notices = collectNotices()
        sut.effects.notice(OnchainEventNotice.Received("tx1", 700uL))
        sut.effects.notice(OnchainEventNotice.Removed("tx2"))
        finish()

        verify(notifier).show(NOTIFICATION)
        verify(cacheStore).setBackgroundReceive(any())
        assertEquals(emptyList(), notices)

        foreground.set(true)
        sut.effects.notice(OnchainEventNotice.Removed("tx3"))
        finish()
        assertEquals(listOf<OnchainEventNotice>(OnchainEventNotice.Removed("tx3")), notices)
    }

    @Test
    fun `a payment first seen in a block with the app off the screen is one notification`() = test {
        foreground.set(false)
        val seen = received(1uL, "tx1")
        val transaction = (seen.kind as OnchainWalletEventKind.Received).transaction
        val blockTime = (Clock.System.now() - 60.seconds).epochSeconds.toULong()
        val confirmed = OnchainWalletEventKind.Confirmed(transaction, "block", 100u, blockTime)
        val store = FakeEventStore()
        val activities = FakeEventActivities()
        // The block is read again by a later start of the app
        repeat(2) {
            val failures = OnchainEventFailureStore(testDispatcher) { File(folder.root, "failures.json") }
            val pump = OnchainEventPump(activities, failures, FakeShownAddresses(), Clock.System, TestTimeSource())
            pump.setEffects(sut.effects)
            store.pending += seen.copy(id = it.toULong() + 1uL, kind = confirmed)
            pump.drain(store, 0)
            finish()
        }

        verify(notifier).show(NOTIFICATION)
        verify(cacheStore).setBackgroundReceive(any())
    }

    @Test
    fun `a received payment waits for the screen that shows it and is lost by no failure`() = test {
        whenever { content.build(any()) }.thenThrow(IllegalStateException("no currency"))
        sut.effects.notice(OnchainEventNotice.Received("tx1", 700uL))
        finish()

        val notices = collectNotices()
        finish()

        assertEquals(listOf<OnchainEventNotice>(OnchainEventNotice.Received("tx1", 700uL)), notices)
        verify(notifier, never()).show(any())
    }

    @Test
    fun `however often a payment is announced it is shown once`() = test {
        val random = Random(20261227)
        val shown = mutableListOf<String>()
        whenever(notifier.show(any())).thenAnswer { shown += "notification" }
        val notices = collectNotices()
        val txids = List(20) { "tx$it" }
        repeat(200) {
            foreground.set(random.nextBoolean())
            sut.effects.notice(OnchainEventNotice.Received(txids.random(random), 1uL))
            if (random.nextInt(3) == 0) runCurrent()
        }
        finish()

        assertEquals(notices.size, notices.map { it.txid }.toSet().size)
        assertEquals(txids.size, notices.size + shown.size)
    }

    private fun received(id: ULong, txid: String) = OnchainWalletEvent(
        id = id,
        txid = txid,
        own = false,
        history = false,
        kind = OnchainWalletEventKind.Received(
            OnchainEventTransaction(
                amountSats = 1_000,
                feeSats = null,
                feeRate = null,
                address = "to-$txid",
                firstSeen = 1uL,
                inputs = emptyList(),
                outputs = listOf(TxOutput("script", "v0_p2wpkh", "to-$txid", 1_000, 0u)),
            ),
        ),
    )
}
