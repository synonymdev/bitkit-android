package to.bitkit.repositories

import com.synonym.bitkitcore.AddressType
import com.synonym.bitkitcore.FeeRates
import com.synonym.bitkitcore.OnchainWalletException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import org.junit.Before
import org.junit.Test
import org.lightningdevkit.ldknode.BalanceDetails
import org.lightningdevkit.ldknode.ChannelDetails
import org.lightningdevkit.ldknode.Event
import org.lightningdevkit.ldknode.LightningBalance
import org.lightningdevkit.ldknode.Node
import org.lightningdevkit.ldknode.NodeException
import org.lightningdevkit.ldknode.PendingSweepBalance
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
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
import to.bitkit.data.AppCacheData
import to.bitkit.data.CacheStore
import to.bitkit.data.ProfileRemovalStore
import to.bitkit.data.SettingsData
import to.bitkit.data.SettingsStore
import to.bitkit.data.backup.VssClientCoordinator
import to.bitkit.data.keychain.Keychain
import to.bitkit.models.CoinSelectionPreference
import to.bitkit.models.NodeLifecycleState
import to.bitkit.models.TransactionSpeed
import to.bitkit.models.WalletScope
import to.bitkit.onchain.OnchainAccount
import to.bitkit.onchain.OnchainBackend
import to.bitkit.onchain.OnchainBalance
import to.bitkit.onchain.OnchainListing
import to.bitkit.onchain.OnchainOutpoint
import to.bitkit.onchain.OnchainPaymentNoLongerDropped
import to.bitkit.onchain.OnchainPendingBroadcastEntry
import to.bitkit.onchain.OnchainPreparedReceipt
import to.bitkit.onchain.OnchainRebroadcastOutcome
import to.bitkit.onchain.OnchainSendAllQuote
import to.bitkit.onchain.OnchainSendOutcome
import to.bitkit.onchain.OnchainSpender
import to.bitkit.onchain.OnchainStoredTransaction
import to.bitkit.onchain.OnchainSyncReason
import to.bitkit.onchain.OnchainTypeLook
import to.bitkit.onchain.OnchainUtxo
import to.bitkit.onchain.OnchainWalletNotOpen
import to.bitkit.onchain.OnchainWalletPhase
import to.bitkit.onchain.PreparedOnchainSend
import to.bitkit.services.ActivityService
import to.bitkit.services.BlocktankService
import to.bitkit.services.CoreService
import to.bitkit.services.LightningService
import to.bitkit.test.BaseUnitTest
import to.bitkit.test.idleOnchainStarter
import to.bitkit.test.idleSparkRepo
import to.bitkit.test.readyOnchainReadiness
import to.bitkit.utils.AppError
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

private typealias LdkHandler = suspend (Event) -> Unit

/** What [LightningRepo] asks of the on-chain wallet of bitkit-core, beside a node that is something else. */
@OptIn(ExperimentalCoroutinesApi::class)
class LightningRepoOnchainTest : BaseUnitTest() {
    private companion object {
        val LOOK_TIMEOUT = 20.seconds
        val TAPROOT = AddressType.P2TR
        val SEGWIT = AddressType.P2WPKH
        val LEGACY = AddressType.P2PKH
        val RATES = FeeRates(fast = 20u, mid = 10u, slow = 5u)
        val COIN = OnchainUtxo(OnchainOutpoint("aa".repeat(32), 0u), 60_000uL)
        val OTHER_COIN = OnchainUtxo(OnchainOutpoint("bb".repeat(32), 1u), 50_000uL)
        const val ADDRESS = "bcrt1qtest"
        const val SERVER = "ssl://test.example.com:50002"
        val SENT = OnchainListing(height = 0u, netSats = -1_141)
        val RECEIVED = OnchainListing(height = 0u, netSats = 1_000)
        val MINED = OnchainListing(height = 5u, netSats = 1_000)
    }

    /** What the wallet, the setting and the node were asked, in order. */
    private val steps = mutableListOf<String>()
    private val loaded = mutableListOf(SEGWIT)
    private val balances = mutableMapOf<AddressType, ULong>()
    private val errors = mutableMapOf<String, Throwable>()

    private val settings = MutableStateFlow(
        SettingsData(selectedAddressType = "nativeSegwit", addressTypesToMonitor = listOf("nativeSegwit")),
    )
    private val settingsStore = mock<SettingsStore> {
        on { data } doReturn settings
        onBlocking { update(any()) } doSuspendableAnswer {
            step("save")
            settings.value = it.getArgument<(SettingsData) -> SettingsData>(0)(settings.value)
        }
    }
    private val entries = mutableListOf<OnchainPendingBroadcastEntry>()
    private val stored = mutableMapOf<String, OnchainStoredTransaction>()
    private var listed: Map<String, OnchainListing>? = emptyMap()
    private var isLookOwed = false
    private var looked: Set<AddressType>? = null
    private val toTell = mutableSetOf<AddressType>()
    private val backend = mock<OnchainBackend> {
        onBlocking { pendingBroadcasts() } doSuspendableAnswer {
            errors["entries"]?.let { error -> throw error }
            entries.toList()
        }
        onBlocking { listedTransactions() } doSuspendableAnswer { listed }
        onBlocking { isTypeLookOwed() } doSuspendableAnswer { isLookOwed }
        onBlocking { typeLook() } doSuspendableAnswer {
            looked?.let { types -> listed?.let { OnchainTypeLook(types, it, startedAtMs = 0) } }
        }
        onBlocking { addTypesToTell(any()) } doSuspendableAnswer {
            step("remember")
            toTell += it.getArgument<Set<AddressType>>(0)
        }
        onBlocking { typesToTell() } doSuspendableAnswer { toTell.toSet() }
        onBlocking { endTypeLook(any()) } doSuspendableAnswer {
            step("end look ${it.getArgument<Set<AddressType>>(0)}")
            looked = null
            true
        }
        onBlocking { monitoredAddressTypes() } doSuspendableAnswer { loaded.toList() }
        onBlocking { setPrimaryAddressType(any()) } doSuspendableAnswer {
            val type = it.getArgument<AddressType>(0)
            step("wallet primary $type")
            loaded.remove(type)
            loaded.add(0, type)
        }
        onBlocking { addMonitoredAddressType(any()) } doSuspendableAnswer {
            step("wallet add ${it.getArgument<AddressType>(0)}")
            loaded += it.getArgument<AddressType>(0)
        }
        onBlocking { removeMonitoredAddressType(any()) } doSuspendableAnswer {
            step("wallet remove ${it.getArgument<AddressType>(0)}")
            loaded -= it.getArgument<AddressType>(0)
        }
        onBlocking { balance(any()) } doSuspendableAnswer {
            val type = it.getArgument<OnchainAccount>(0).addressType
            step("balance $type")
            val sats = balances[type] ?: 0uL
            OnchainBalance(sats, sats)
        }
    }
    private var ldkHandler: LdkHandler? = null
    private val noNodeBalances = mock<BalanceDetails> {
        on { lightningBalances } doReturn emptyList()
        on { pendingBalancesFromChannelClosures } doReturn emptyList()
    }
    private val lightningService = mock<LightningService> {
        on { balances } doReturn noNodeBalances
        onBlocking { start(anyOrNull(), any()) } doSuspendableAnswer {
            step("node start")
            @Suppress("UNCHECKED_CAST")
            ldkHandler = it.arguments[1] as LdkHandler
        }
        onBlocking { aresRequiredPeersInNetworkGraph() } doReturn true
        onBlocking { isLegacyRoutingDataCleared(any()) } doReturn true
        onBlocking { setPrimaryAddressType(any()) } doSuspendableAnswer {
            step("node primary ${it.getArgument<AddressType>(0)}")
        }
        onBlocking { addAddressTypeToMonitor(any()) } doSuspendableAnswer {
            step("node add ${it.getArgument<AddressType>(0)}")
        }
        onBlocking { removeAddressTypeFromMonitor(any()) } doSuspendableAnswer {
            step("node remove ${it.getArgument<AddressType>(0)}")
        }
    }
    private val starter = idleOnchainStarter()
    private val readiness = readyOnchainReadiness()
    private val attemptStore = mock<OnchainSendAttemptStore>()
    private val preActivityMetadataRepo = mock<PreActivityMetadataRepo>()
    private val coreService = mock<CoreService>()
    private lateinit var sut: LightningRepo

    @Before
    fun setUp() {
        val blocktank = mock<BlocktankService>()
        whenever(coreService.blocktank).thenReturn(blocktank)
        val activityService = mock<ActivityService>()
        whenever(coreService.activity).thenReturn(activityService)
        whenever { activityService.storedOnchainTransaction(any(), anyOrNull()) }.doSuspendableAnswer {
            stored[it.getArgument<String>(0)]
        }
        val cacheStore = mock<CacheStore> {
            on { data } doReturn flowOf(AppCacheData(onchainAddress = "bcrt1qown", ldkSendHashesSeeded = true))
        }
        val connectivityRepo = mock<ConnectivityRepo> {
            on { isOnline } doReturn MutableStateFlow(ConnectivityState.CONNECTED)
        }
        sut = LightningRepo(
            bgDispatcher = testDispatcher,
            lightningService = lightningService,
            onchainBackend = backend,
            onchainReader = mock(),
            onchainReadiness = readiness,
            settingsStore = settingsStore,
            coreService = coreService,
            keychain = mock<Keychain>(),
            lnurlService = mock(),
            cacheStore = cacheStore,
            preActivityMetadataRepo = preActivityMetadataRepo,
            onchainSendAttemptStore = attemptStore,
            connectivityRepo = connectivityRepo,
            vssBackupClientLdk = mock(),
            vssClients = VssClientCoordinator(),
            urlValidator = { Result.success(Unit) },
            electrumProbeService = mock { onBlocking { probe(any(), any()) } doReturn Result.success(Unit) },
            profileRemovalStore = ProfileRemovalStore.inMemoryForTesting(),
            sparkRepo = idleSparkRepo(),
            storedPayments = mock(),
            onchainStarter = { starter },
            nodeStopWork = mock(),
        )
    }

    private fun step(name: String) {
        steps += name
        errors[name]?.let { throw it }
    }

    private suspend fun startNode() {
        whenever(lightningService.node).thenReturn(mock())
        assertTrue(sut.start(shouldRetry = false).isSuccess)
        steps.clear()
    }

    private fun monitor(vararg types: String, selected: String = "nativeSegwit") {
        settings.value = SettingsData(selectedAddressType = selected, addressTypesToMonitor = types.toList())
    }

    // region address types with the coins of an open payment

    /** A payment that spends one coin, which came to an address of [type]. */
    private fun payment(
        txid: String,
        type: AddressType?,
        state: OnchainPendingBroadcastEntry.State = OnchainPendingBroadcastEntry.State.DROPPED,
        kind: OnchainPendingBroadcastEntry.Kind = OnchainPendingBroadcastEntry.Kind.SEND,
    ) {
        entries += OnchainPendingBroadcastEntry(txid, state, kind, 141uL, null, Instant.fromEpochSeconds(1))
        stored[txid] = OnchainStoredTransaction(listOf(coin(txid, type)), emptyList())
    }

    /** Output 1 of a stored transaction, listed before output 0, which paid somebody else. */
    private fun coin(name: String, type: AddressType?): OnchainOutpoint {
        val address = when (type) {
            TAPROOT -> "bcrt1pown"
            LEGACY -> "mown"
            AddressType.P2SH -> "2own"
            SEGWIT -> "bcrt1qown"
            else -> null
        }
        val outputs = listOf(
            OnchainSpender.Output(address, 1_000uL, vout = 1u),
            OnchainSpender.Output("bcrt1qother", 1_000uL, vout = 0u),
        )
        if (type != null) stored["paid $name"] = OnchainStoredTransaction(listOf(COIN.outpoint), outputs)
        return OnchainOutpoint("paid $name", 1u)
    }

    private fun openAttempt(vararg coins: OnchainOutpoint) = OnchainSendAttempt(
        walletId = WalletScope.default, attemptId = "attempt", requestId = null, orderId = null,
        address = ADDRESS, amountSats = 1_000uL, isMaxAmount = false, feeRateSatsPerVByte = 1uL, isTransfer = false,
        channelId = null, tags = emptyList(), evidence = OnchainSendEvidence.Unknown, txid = "attempt tx",
        originalInputs = coins.toList(), candidateTxids = listOf("attempt tx"),
    )

    @Test
    fun `a type stays on while a payment in any state spends a coin of it`() = test {
        startNode()
        for (state in OnchainPendingBroadcastEntry.State.entries) {
            for (kind in OnchainPendingBroadcastEntry.Kind.entries) {
                monitor("nativeSegwit", "taproot", "legacy")
                loaded.clear()
                loaded += listOf(SEGWIT, TAPROOT, LEGACY)
                entries.clear()
                payment("tx", TAPROOT, state, kind)

                val error = sut.setMonitoring(TAPROOT, enabled = false).exceptionOrNull()

                assertIs<AddressTypeInOpenPaymentError>(error)
                assertEquals(listOf("nativeSegwit", "taproot", "legacy"), settings.value.addressTypesToMonitor)
                assertTrue(sut.setMonitoring(LEGACY, enabled = false).isSuccess)
            }
        }
    }

    @Test
    fun `a type stays on while the open attempt spends a coin of it`() = test {
        startNode()
        monitor("nativeSegwit", "taproot")
        loaded += TAPROOT
        whenever(attemptStore.current()).thenReturn(openAttempt(coin("a", SEGWIT), coin("b", TAPROOT)))
        assertIs<AddressTypeInOpenPaymentError>(sut.setMonitoring(TAPROOT, enabled = false).exceptionOrNull())

        val closed = openAttempt(coin("b", TAPROOT)).copy(evidence = OnchainSendEvidence.Accepted)
        whenever(attemptStore.current()).thenReturn(closed)
        assertTrue(sut.setMonitoring(TAPROOT, enabled = false).isSuccess)
    }

    @Test
    fun `a type stays on while a payment or its coins cannot be read`() = test {
        startNode()
        monitor("nativeSegwit", "taproot")
        loaded += TAPROOT
        suspend fun assertRefused() {
            val message = sut.setMonitoring(TAPROOT, enabled = false).exceptionOrNull()?.message.orEmpty()
            // The settings screen finds its text by these words, and it must not name a balance
            assertTrue("verify" in message && "has balance" !in message, message)
            assertEquals(listOf("nativeSegwit", "taproot"), settings.value.addressTypesToMonitor)
        }
        payment("tx", null)
        assertRefused()
        stored.clear()
        assertRefused()

        entries.clear()
        errors["entries"] = IllegalStateException("store")
        assertRefused()
        errors.clear()

        doSuspendableAnswer { error("keychain") }.whenever(attemptStore).current()
        assertRefused()
        doSuspendableAnswer { openAttempt() }.whenever(attemptStore).current()
        assertRefused()
    }

    @Test
    fun `a type a payment began to use while the node let go of it is put back`() = test {
        startNode()
        monitor("nativeSegwit", "taproot")
        loaded += TAPROOT
        whenever(lightningService.removeAddressTypeFromMonitor(any())).doSuspendableAnswer {
            payment("tx", TAPROOT)
        }

        assertIs<AddressTypeInOpenPaymentError>(sut.setMonitoring(TAPROOT, enabled = false).exceptionOrNull())

        assertEquals(setOf("nativeSegwit", "taproot"), settings.value.addressTypesToMonitor.toSet())
        assertTrue(TAPROOT in loaded)
    }

    @Test
    fun `the prune after a restore keeps a type with the coins of an open payment`() = test {
        startNode()
        monitor("nativeSegwit", "taproot", "legacy")
        loaded += listOf(TAPROOT, LEGACY)
        payment("tx", TAPROOT)

        // Not done: it looks again after the payment
        assertFalse(sut.pruneEmptyAddressTypesAfterRestore())

        assertEquals(setOf("nativeSegwit", "taproot"), settings.value.addressTypesToMonitor.toSet())
    }

    @Test
    fun `a type that is off is turned on once when a dropped payment returned coins there`() = test {
        startNode()
        payment("unknown", LEGACY, OnchainPendingBroadcastEntry.State.UNKNOWN)
        payment("accepted", LEGACY, OnchainPendingBroadcastEntry.State.ACCEPTED)
        payment("on", SEGWIT)
        payment("unread", null)
        assertEquals(emptyMap(), sut.monitorTypesOfReturnedCoins())

        payment("tx", TAPROOT)
        assertEquals(mapOf(TAPROOT to "tx"), sut.monitorTypesOfReturnedCoins())
        assertEquals(listOf("nativeSegwit", "taproot"), settings.value.addressTypesToMonitor)
        assertEquals(listOf(SEGWIT, TAPROOT), loaded)
        assertTrue("node add P2TR" in steps)

        assertEquals(emptyMap(), sut.monitorTypesOfReturnedCoins())
    }

    @Test
    fun `a returned coin that cannot be read does not hold back the type of another one`() = test {
        startNode()
        payment("tx", TAPROOT)
        stored["tx"] = OnchainStoredTransaction(listOf(coin("unread", null), coin("read", TAPROOT)), emptyList())

        assertEquals(mapOf(TAPROOT to "tx"), sut.monitorTypesOfReturnedCoins())
        assertEquals(listOf(SEGWIT, TAPROOT), loaded)

        // The other way round it is not enough: the coin that cannot be read may be of the type
        monitor("nativeSegwit", "taproot", "legacy")
        loaded += LEGACY
        assertTrue("verify" in sut.setMonitoring(LEGACY, enabled = false).exceptionOrNull()?.message.orEmpty())
    }

    @Test
    fun `an open attempt turns its type on only while the wallet has no record of it`() = test {
        startNode()
        whenever(attemptStore.current()).thenReturn(openAttempt(coin("a", LEGACY)))
        payment("ATTEMPT TX", LEGACY, OnchainPendingBroadcastEntry.State.UNKNOWN)
        assertEquals(emptyMap(), sut.monitorTypesOfReturnedCoins())

        entries.clear()
        assertEquals(mapOf(LEGACY to "attempt tx"), sut.monitorTypesOfReturnedCoins())
    }

    /** An unconfirmed payment of a released version: listed, with stored coins and without a record. */
    private fun oldPayment(txid: String, vararg coins: OnchainOutpoint) {
        stored[txid] = OnchainStoredTransaction(coins.toList(), emptyList())
        listed = listed.orEmpty() + (txid to SENT) + coins.filter { it.txid in stored }.associate { it.txid to MINED }
    }

    @Test
    fun `a type stays on while a listed payment without a record spends a coin of it`() = test(LOOK_TIMEOUT) {
        startNode()
        monitor("nativeSegwit", "taproot", "legacy")
        loaded += listOf(TAPROOT, LEGACY)
        oldPayment("old", coin("a", TAPROOT))

        assertIs<AddressTypeInOpenPaymentError>(sut.setMonitoring(TAPROOT, enabled = false).exceptionOrNull())
        assertTrue(sut.setMonitoring(LEGACY, enabled = false).isSuccess)

        listed = listed.orEmpty() + ("old" to MINED)
        assertTrue(sut.setMonitoring(TAPROOT, enabled = false).isSuccess)
    }

    @Test
    fun `a payment that is stored and not listed keeps no type on`() = test(LOOK_TIMEOUT) {
        startNode()
        monitor("nativeSegwit", "taproot")
        loaded += TAPROOT
        oldPayment("old", coin("a", TAPROOT))
        listed = emptyMap()

        assertTrue(sut.setMonitoring(TAPROOT, enabled = false).isSuccess)
    }

    @Test
    fun `a payment from somebody else keeps no other type on`() = test(LOOK_TIMEOUT) {
        startNode()
        monitor("nativeSegwit", "taproot")
        loaded += TAPROOT
        // What it spends is not read, so it need not be stored
        listed = mapOf("in" to RECEIVED)
        assertTrue(sut.setMonitoring(TAPROOT, enabled = false).isSuccess)
    }

    @Test
    fun `who pays twice from their change keeps no empty type on`() = test(LOOK_TIMEOUT) {
        startNode()
        looked = setOf(TAPROOT)
        // The change of the first payment is on Taproot too, and its transaction is in the wallet's list
        oldPayment("second", coin("first", TAPROOT))
        listed = listed.orEmpty() + ("second" to RECEIVED)

        sut.endTypeLook()

        assertEquals(listOf("nativeSegwit"), settings.value.addressTypesToMonitor)
        assertEquals(emptySet(), sut.typesToTell())
        assertTrue("end look [P2TR]" in steps)
    }

    @Test
    fun `a payment to an own address keeps the type it spends from on`() = test(LOOK_TIMEOUT) {
        startNode()
        looked = setOf(TAPROOT, LEGACY)
        oldPayment("self", coin("a", TAPROOT))
        listed = listed.orEmpty() + ("self" to OnchainListing(height = 0u, netSats = -141))

        sut.endTypeLook()

        assertEquals(setOf(TAPROOT), sut.typesToTell())
    }

    @Test
    fun `a child that speeds an incoming payment up keeps the type of that payment on`() = test(LOOK_TIMEOUT) {
        startNode()
        looked = setOf(TAPROOT, LEGACY)
        oldPayment("child", coin("in", TAPROOT))
        listed = mapOf("child" to OnchainListing(height = 0u, netSats = -300), "paid in" to RECEIVED)

        sut.endTypeLook()

        assertEquals(setOf(TAPROOT), sut.typesToTell())
    }

    @Test
    fun `a payment of the wallet without a listed parent keeps the type on`() = test(LOOK_TIMEOUT) {
        startNode()
        looked = setOf(TAPROOT)
        oldPayment("old", OnchainOutpoint("unlisted", 0u))

        sut.endTypeLook()

        assertEquals(setOf(TAPROOT), sut.typesToTell())
    }

    @Test
    fun `no type is turned off before the look at the types that are off is done`() = test(LOOK_TIMEOUT) {
        startNode()
        monitor("nativeSegwit", "taproot")
        loaded += TAPROOT
        isLookOwed = true

        assertIs<OnchainHistoryNotCompleteError>(sut.setMonitoring(TAPROOT, enabled = false).exceptionOrNull())
        assertFalse(sut.pruneEmptyAddressTypesAfterRestore())
        assertTrue("taproot" in settings.value.addressTypesToMonitor)

        isLookOwed = false
        assertTrue(sut.setMonitoring(TAPROOT, enabled = false).isSuccess)
    }

    @Test
    fun `a type stays on while a listed payment or its parent has no stored coins`() = test(LOOK_TIMEOUT) {
        startNode()
        monitor("nativeSegwit", "taproot")
        loaded += TAPROOT
        suspend fun assertRefused() {
            assertTrue("verify" in sut.setMonitoring(TAPROOT, enabled = false).exceptionOrNull()?.message.orEmpty())
        }
        listed = mapOf("unread" to SENT)
        assertRefused()

        oldPayment("old", coin("a", TAPROOT))
        listed = mapOf("old" to SENT, "paid a" to MINED)
        stored -= "paid a"
        assertRefused()
    }

    @Test
    fun `turning a type off waits for the end of a sync that lists payments`() = test(LOOK_TIMEOUT) {
        startNode()
        monitor("nativeSegwit", "taproot")
        loaded += TAPROOT
        listed = null
        assertTrue("verify" in sut.setMonitoring(TAPROOT, enabled = false).exceptionOrNull()?.message.orEmpty())

        whenever(starter.sync(OnchainSyncReason.RETRY)).doSuspendableAnswer {
            listed = emptyMap()
            Result.success(Unit)
        }
        assertTrue(sut.setMonitoring(TAPROOT, enabled = false).isSuccess)
    }

    @Test
    fun `the prune after a restore keeps the type of an open payment and takes it later`() = test(LOOK_TIMEOUT) {
        startNode()
        monitor("nativeSegwit", "taproot")
        loaded += TAPROOT
        oldPayment("old", coin("a", TAPROOT))
        assertFalse(sut.pruneEmptyAddressTypesAfterRestore())
        assertEquals(setOf("nativeSegwit", "taproot"), settings.value.addressTypesToMonitor.toSet())

        listed = listed.orEmpty() + ("old" to MINED)
        assertTrue(sut.pruneEmptyAddressTypesAfterRestore())
        assertEquals(listOf("nativeSegwit"), settings.value.addressTypesToMonitor)
    }

    @Test
    fun `the look turns on types with coins or an open payment and takes the empty one away`() = test(LOOK_TIMEOUT) {
        startNode()
        looked = setOf(TAPROOT, LEGACY, AddressType.P2SH)
        balances[LEGACY] = 5_000uL
        oldPayment("old", coin("a", TAPROOT))

        sut.endTypeLook()

        assertEquals(setOf("nativeSegwit", "taproot", "legacy"), settings.value.addressTypesToMonitor.toSet())
        assertEquals(setOf(TAPROOT, LEGACY), sut.typesToTell())
        assertTrue("node add P2TR" in steps && "node add P2PKH" in steps && "node add P2SH" !in steps)
        // The user is told also when the app dies in between, and the mark comes last
        assertTrue(steps.indexOf("remember") < steps.indexOf("save"))
        assertEquals("end look [P2SH]", steps.last { it.startsWith("end look") || it == "save" })
    }

    @Test
    fun `an empty type stays off without a word`() = test(LOOK_TIMEOUT) {
        startNode()
        looked = setOf(TAPROOT)

        sut.endTypeLook()

        assertEquals(listOf("nativeSegwit"), settings.value.addressTypesToMonitor)
        assertEquals(emptySet(), sut.typesToTell())
        assertTrue("end look [P2TR]" in steps && "remember" !in steps)
    }

    @Test
    fun `the look turns a type on when what it is needed for cannot be read`() = test(LOOK_TIMEOUT) {
        startNode()
        for (failure in listOf("entries", "balance P2TR")) {
            monitor("nativeSegwit")
            loaded.clear()
            loaded += SEGWIT
            looked = setOf(TAPROOT)
            errors[failure] = IllegalStateException("store")
            sut.endTypeLook()
            assertEquals(listOf("nativeSegwit", "taproot"), settings.value.addressTypesToMonitor, failure)
            errors.clear()
        }
    }

    @Test
    fun `the look goes on later when a setting cannot be saved or a type is being changed`() = test(LOOK_TIMEOUT) {
        startNode()
        looked = setOf(TAPROOT)
        balances[TAPROOT] = 5_000uL
        errors["save"] = IllegalStateException("disk")
        assertFailsWith<IllegalStateException> { sut.endTypeLook() }
        assertEquals(setOf(TAPROOT), looked)
        errors.clear()

        val told = CompletableDeferred<Unit>()
        doSuspendableAnswer { told.await() }.whenever(lightningService).addAddressTypeToMonitor(LEGACY)
        val change = async { sut.setMonitoring(LEGACY, enabled = true) }
        runCurrent()
        sut.endTypeLook()
        assertEquals(setOf(TAPROOT), looked)
        told.complete(Unit)
        change.await()

        sut.endTypeLook()
        assertNull(looked)
        assertTrue("taproot" in settings.value.addressTypesToMonitor)
    }

    @Test
    fun `a type a dropped payment turned on is not told again by the look`() = test(LOOK_TIMEOUT) {
        startNode()
        looked = setOf(TAPROOT)
        payment("tx", TAPROOT)

        assertEquals(mapOf(TAPROOT to "tx"), sut.monitorTypesOfReturnedCoins())
        sut.endTypeLook()

        assertEquals(emptySet(), sut.typesToTell())
        assertNull(looked)
    }

    @Test
    fun `a coin is gone only by the view of a sync of this run that did not fail since`() = test {
        val attempt = openAttempt(coin("a", SEGWIT))
        whenever(backend.isCoinGone(attempt)).thenReturn(true)
        assertFalse(sut.isOnchainCoinGone(attempt), "no sync in this run")

        readiness.update { it.copy(lastSyncAt = Instant.fromEpochSeconds(1)) }
        assertTrue(sut.isOnchainCoinGone(attempt))

        readiness.update { it.copy(isLastSyncFailed = true) }
        assertFalse(sut.isOnchainCoinGone(attempt))
    }

    @Test
    fun `the coins that are left cancel only with a complete view and the missing coin's type on`() = test {
        val missing = coin("gone", TAPROOT)
        val attempt = openAttempt(coin("left", SEGWIT), missing)
        whenever(backend.missingCoins(eq(attempt), any())).thenReturn(setOf(missing))
        whenever(backend.confirmedSpender(any(), any())).thenReturn(null)
        whenever(backend.isCoinGone(attempt)).thenReturn(false)
        monitor("nativeSegwit", "taproot")
        assertFalse(sut.canCancelWithRemainingCoins(attempt), "no sync in this run")

        val complete = readiness.state.value.copy(lastSyncAt = Instant.fromEpochSeconds(1))
        val incomplete = listOf(
            complete.copy(isLastSyncFailed = true),
            complete.copy(scanOwed = true),
            complete.copy(importOwed = true),
            complete.copy(syncOwed = true),
            complete.copy(isScanRunning = true),
        )
        for (state in incomplete) {
            readiness.update { state }
            assertFalse(sut.canCancelWithRemainingCoins(attempt), "$state")
        }
        readiness.update { complete }
        assertTrue(sut.canCancelWithRemainingCoins(attempt))

        monitor("nativeSegwit")
        assertFalse(sut.canCancelWithRemainingCoins(attempt), "the type is off")
        monitor("nativeSegwit", "taproot")

        whenever(backend.isCoinGone(attempt)).thenReturn(true)
        assertFalse(sut.canCancelWithRemainingCoins(attempt), "the attempt can end without a transaction")
    }

    @Test
    fun `a type waits for the next sync while another change runs`() = test {
        startNode()
        payment("tx", TAPROOT)
        val told = CompletableDeferred<Unit>()
        doSuspendableAnswer { told.await() }.whenever(lightningService).addAddressTypeToMonitor(LEGACY)
        val change = async { sut.setMonitoring(LEGACY, enabled = true) }
        runCurrent()
        assertEquals(emptyMap(), sut.monitorTypesOfReturnedCoins())

        told.complete(Unit)
        change.await()
        assertEquals(mapOf(TAPROOT to "tx"), sut.monitorTypesOfReturnedCoins())
    }

    // endregion

    // region a transaction sent again unchanged

    @Test
    fun `a sync follows a rebroadcast with any answer`() = test {
        val answers = listOf(
            OnchainRebroadcastOutcome.Accepted,
            OnchainRebroadcastOutcome.Unknown,
            OnchainRebroadcastOutcome.Refused("FEE_TOO_LOW"),
        )
        payment("txid", SEGWIT)
        for (answer in answers) {
            whenever(backend.rebroadcast("txid")).thenReturn(answer)
            assertEquals(answer, sut.rebroadcastOnchain("txid") {}.getOrThrow())
        }
        verify(starter, times(answers.size)).afterOwnTransaction()
    }

    @Test
    fun `an error of a rebroadcast reaches the caller and asks for a sync`() = test {
        val failure = OnchainWalletException.InputsAlreadySpent()
        payment("txid", SEGWIT)
        doSuspendableAnswer { throw failure }.whenever(backend).rebroadcast("txid")

        assertSame(failure, sut.rebroadcastOnchain("txid") {}.exceptionOrNull())

        verify(starter, never()).afterOwnTransaction()
        verify(starter).requestSync(OnchainSyncReason.SEND_REFUSED)
    }

    @Test
    fun `a coin that is missing is gone only while its address type is on and the coins can be read`() = test {
        payment("txid", SEGWIT)
        settings.value = settings.value.copy(
            selectedAddressType = "nativeSegwit",
            addressTypesToMonitor = listOf("nativeSegwit"),
        )
        whenever(backend.spendableOutputs()).thenReturn(emptyList())
        assertTrue(sut.hasLostCoin("txid"))

        settings.value = settings.value.copy(
            selectedAddressType = "taproot",
            addressTypesToMonitor = listOf("taproot"),
        )
        assertFalse(sut.hasLostCoin("txid"))

        settings.value = settings.value.copy(addressTypesToMonitor = listOf("nativeSegwit", "taproot"))
        assertTrue(sut.hasLostCoin("txid"))
        doSuspendableAnswer { throw OnchainWalletException.Connection("off") }.whenever(backend).spendableOutputs()
        assertFalse(sut.hasLostCoin("txid"))
    }

    @Test
    fun `a payment that may not be sent, or that a sync found again, is not sent`() = test {
        payment("txid", SEGWIT)
        val refusal = IllegalStateException("request ended")
        assertSame(refusal, sut.rebroadcastOnchain("txid") { throw refusal }.exceptionOrNull())

        // Found while it was authorized
        val found = sut.rebroadcastOnchain("txid") {
            entries[0] = entries[0].copy(state = OnchainPendingBroadcastEntry.State.ACCEPTED)
        }
        assertIs<OnchainPaymentNoLongerDropped>(found.exceptionOrNull())
        entries.clear()
        assertIs<OnchainPaymentNoLongerDropped>(sut.rebroadcastOnchain("txid") {}.exceptionOrNull())

        verify(backend, never()).rebroadcast(any())
        verify(starter, times(3)).requestSync(OnchainSyncReason.SEND_REFUSED)
    }

    // endregion

    // region child fee rate

    @Test
    fun `a child takes the app's fast rate when the server has no estimate`() = test {
        val blocktank = coreService.blocktank
        whenever(blocktank.getFees()).thenReturn(Result.success(RATES))
        doSuspendableAnswer { throw OnchainWalletException.FeeEstimateUnavailable() }
            .whenever(backend).cpfpFeeRate("parent")
        whenever(backend.cpfpFeeRateForTarget("parent", RATES.fast.toULong())).thenReturn(37uL)

        assertEquals(37uL, sut.calculateCpfpFeeRate("parent").getOrThrow())
    }

    @Test
    fun `without a rate of the app the missing estimate stays the error`() = test {
        val blocktank = coreService.blocktank
        doSuspendableAnswer { throw OnchainWalletException.FeeEstimateUnavailable() }
            .whenever(backend).cpfpFeeRate("parent")
        val noRates = listOf(Result.failure(AppError("no fees")), Result.success(RATES.copy(fast = 0u)))
        for (fees in noRates) {
            whenever(blocktank.getFees()).thenReturn(fees)

            val error = sut.calculateCpfpFeeRate("parent").exceptionOrNull()

            assertIs<OnchainWalletException.FeeEstimateUnavailable>(error)
        }
        verify(backend, never()).cpfpFeeRateForTarget(any(), any())
    }

    @Test
    fun `a child takes the app's fast rate itself when the fee of its parent is not known`() = test {
        val blocktank = coreService.blocktank
        whenever(blocktank.getFees()).thenReturn(Result.success(RATES))
        doSuspendableAnswer { throw OnchainWalletException.TransactionFeeUnknown() }
            .whenever(backend).cpfpFeeRate("parent")

        assertEquals(RATES.fast.toULong(), sut.calculateCpfpFeeRate("parent").getOrThrow())

        // The wallet cannot work out a rate for both from the app's rate either
        doSuspendableAnswer { throw OnchainWalletException.FeeEstimateUnavailable() }
            .whenever(backend).cpfpFeeRate("parent")
        doSuspendableAnswer { throw OnchainWalletException.TransactionFeeUnknown() }
            .whenever(backend).cpfpFeeRateForTarget(any(), any())

        assertEquals(RATES.fast.toULong(), sut.calculateCpfpFeeRate("parent").getOrThrow())
    }

    @Test
    fun `any other failure of the child's rate is not answered with a rate of the app`() = test {
        val blocktank = coreService.blocktank
        whenever(blocktank.getFees()).thenReturn(Result.success(RATES))
        doSuspendableAnswer { throw OnchainWalletException.UneconomicalOutputs() }
            .whenever(backend).cpfpFeeRate("parent")

        val error = sut.calculateCpfpFeeRate("parent").exceptionOrNull()

        assertIs<OnchainWalletException.UneconomicalOutputs>(error)
        verify(backend, never()).cpfpFeeRateForTarget(any(), any())
    }

    @Test
    fun `a boost sheet that closes while the app's rate is read ends as cancelled`() = test {
        val blocktank = coreService.blocktank
        doSuspendableAnswer { throw CancellationException("closed") }.whenever(blocktank).getFees()
        doSuspendableAnswer { throw OnchainWalletException.FeeEstimateUnavailable() }
            .whenever(backend).cpfpFeeRate("parent")

        assertFailsWith<CancellationException> { sut.calculateCpfpFeeRate("parent") }
    }

    // endregion

    // region address types

    @Test
    fun `a new address type goes to the wallet, then the setting, then the node, and is scanned`() = test {
        startNode()

        assertTrue(sut.updateAddressType("taproot", listOf("taproot")).isSuccess)

        assertEquals(listOf("wallet primary P2TR", "save", "node primary P2TR"), steps)
        assertEquals("taproot", settings.value.selectedAddressType)
        // Native SegWit stays: Blocktank pays refunds to it
        assertEquals(listOf("nativeSegwit", "taproot"), settings.value.addressTypesToMonitor.sorted())
        verify(starter).scanSoon()
    }

    @Test
    fun `a new address type needs no node, and one the wallet has needs no scan`() = test {
        loaded += TAPROOT

        assertTrue(sut.updateAddressType("taproot", listOf("taproot", "nativeSegwit")).isSuccess)

        assertEquals(listOf("wallet primary P2TR", "save"), steps)
        verify(starter, never()).scanSoon()
    }

    @Test
    fun `nothing is saved when the wallet refuses a new address type`() = test {
        startNode()
        val before = settings.value
        errors["wallet primary P2TR"] = IllegalStateException("store busy")

        assertTrue(sut.updateAddressType("taproot", listOf("taproot")).isFailure)

        assertEquals(before, settings.value)
        assertTrue(steps.none { it.startsWith("node") })
        verify(starter, never()).scanSoon()
    }

    @Test
    fun `a new type the node refuses is not selected and stays monitored, as change can be there`() = test {
        startNode()
        // A payment sent while the node is told gives its change to the new type
        whenever(lightningService.setPrimaryAddressType(any())).doSuspendableAnswer {
            balances[TAPROOT] = 5_000uL
            error("refused")
        }

        assertTrue(sut.updateAddressType("taproot", listOf("taproot")).isFailure)

        assertEquals("nativeSegwit", settings.value.selectedAddressType)
        assertEquals(listOf("nativeSegwit", "taproot"), settings.value.addressTypesToMonitor.sorted())
        assertEquals(listOf(SEGWIT, TAPROOT), loaded)
        assertTrue(steps.none { "remove" in it })
        assertFalse(sut.isChangingAddressType())
    }

    @Test
    fun `a new type stays monitored when the wallet throws after it switched, or does not go back`() = test {
        var switched = false
        doSuspendableAnswer {
            val type = it.getArgument<AddressType>(0)
            // It switches and then throws, and the way back is refused
            if (type == TAPROOT) loaded.add(0, type)
            switched = true
            error("store busy")
        }.whenever(backend).setPrimaryAddressType(any())

        assertTrue(sut.updateAddressType("taproot", listOf("taproot")).isFailure)

        assertTrue(switched)
        assertEquals("nativeSegwit", settings.value.selectedAddressType)
        assertEquals(listOf("nativeSegwit", "taproot"), settings.value.addressTypesToMonitor.sorted())

        // Also when nobody can say what the wallet has
        monitor("nativeSegwit")
        var reads = 0
        whenever(backend.monitoredAddressTypes()).doSuspendableAnswer {
            if (reads++ > 0) error("closed")
            listOf(SEGWIT)
        }
        assertTrue(sut.updateAddressType("taproot", listOf("taproot")).isFailure)
        assertEquals(listOf("nativeSegwit", "taproot"), settings.value.addressTypesToMonitor.sorted())
    }

    @Test
    fun `the old type is saved with the new one before the node is told, although no list had it`() = test {
        startNode()
        monitor("nativeSegwit", selected = "legacy")
        var toldWith: List<String>? = null
        whenever(lightningService.setPrimaryAddressType(any())).doSuspendableAnswer {
            toldWith = settings.value.addressTypesToMonitor
        }

        assertTrue(sut.updateAddressType("taproot", listOf("taproot")).isSuccess)

        assertEquals(listOf("legacy", "nativeSegwit", "taproot"), assertNotNull(toldWith).sorted())
        assertEquals("taproot", settings.value.selectedAddressType)
    }

    @Test
    fun `a new type stays monitored when the wallet switched and then closed`() = test {
        val switched = CompletableDeferred<Unit>()
        doSuspendableAnswer {
            step("wallet primary ${it.getArgument<AddressType>(0)}")
            if (switched.isCompleted) throw OnchainWalletNotOpen()
            switched.complete(Unit)
        }.whenever(backend).setPrimaryAddressType(any())
        whenever(backend.monitoredAddressTypes()).doSuspendableAnswer {
            if (switched.isCompleted) throw OnchainWalletNotOpen()
            loaded.toList()
        }

        assertTrue(sut.updateAddressType("taproot", listOf("taproot")).isFailure)

        assertTrue(switched.isCompleted)
        assertEquals("nativeSegwit", settings.value.selectedAddressType)
        assertEquals(listOf("nativeSegwit", "taproot"), settings.value.addressTypesToMonitor.sorted())
    }

    @Test
    fun `a new address type drops none that the setting names, also when the wallet does not have it`() = test {
        monitor("nativeSegwit", "legacy")

        assertTrue(sut.updateAddressType("taproot", listOf("taproot")).isSuccess)

        assertEquals(listOf("legacy", "nativeSegwit", "taproot"), settings.value.addressTypesToMonitor.sorted())
    }

    @Test
    fun `a type that got money while the node was told stays, and so does one whose balance cannot be read`() = test {
        startNode()
        val calls = listOf<suspend () -> Unit>(
            {
                val message = assertNotNull(sut.setMonitoring(TAPROOT, enabled = false).exceptionOrNull()?.message)
                assertTrue((if (errors.isEmpty()) "has balance" else "verify") in message, message)
            },
            { assertTrue(sut.pruneEmptyAddressTypesAfterRestore()) },
        )
        for (call in calls) {
            for (sats in listOf(1uL, null)) {
                monitor("nativeSegwit", "taproot")
                loaded.clear()
                loaded += listOf(SEGWIT, TAPROOT)
                balances.clear()
                errors.clear()
                var isTold = false
                doSuspendableAnswer {
                    isTold = true
                    if (sats == null) errors["balance P2TR"] = IllegalStateException("closed")
                    balances[TAPROOT] = sats ?: 0uL
                }.whenever(lightningService).removeAddressTypeFromMonitor(any())

                call()

                assertTrue(isTold)
                assertEquals(listOf("nativeSegwit", "taproot"), settings.value.addressTypesToMonitor)
                assertEquals(listOf(SEGWIT, TAPROOT), loaded)
            }
        }
    }

    @Test
    fun `a type the node does not have can be turned off, unless it holds money`() = test {
        startNode()
        for (sats in listOf(0uL, 1uL)) {
            monitor("nativeSegwit", "taproot")
            loaded.clear()
            loaded += listOf(SEGWIT, TAPROOT)
            balances.clear()
            doSuspendableAnswer {
                balances[TAPROOT] = sats
                throw AppError(NodeException.AddressTypeNotMonitored("not monitored"))
            }.whenever(lightningService).removeAddressTypeFromMonitor(any())

            assertEquals(sats == 0uL, sut.setMonitoring(TAPROOT, enabled = false).isSuccess)

            assertEquals(sats != 0uL, "taproot" in settings.value.addressTypesToMonitor)
            assertEquals(sats != 0uL, TAPROOT in loaded)
        }
    }

    @Test
    fun `a wipe while the balance is read again neither adds nor removes a type of the next wallet`() = test {
        for (error in listOf(null, IllegalStateException("closed"))) {
            monitor("nativeSegwit", "taproot")
            loaded.clear()
            loaded += listOf(SEGWIT, TAPROOT)
            val read = CompletableDeferred<Unit>()
            var reads = 0
            doSuspendableAnswer {
                // The first two are of the refusals
                if (++reads > 2) {
                    read.await()
                    error?.let { e -> throw e }
                }
                OnchainBalance(0uL, 0uL)
            }.whenever(backend).balance(any())
            val change = async { sut.setMonitoring(TAPROOT, enabled = false) }
            runCurrent()
            assertFalse(change.isCompleted)

            sut.wipeStorage(0)
            monitor("nativeSegwit")
            loaded.clear()
            loaded += SEGWIT
            steps.clear()
            read.complete(Unit)

            assertIs<WalletReplacedError>(change.await().exceptionOrNull())
            assertEquals(listOf("nativeSegwit"), settings.value.addressTypesToMonitor)
            assertTrue(steps.none { it.startsWith("wallet") }, "$steps")
        }
    }

    @Test
    fun `a caller that leaves does not end a change half way`() = test {
        startNode()
        val saving = CompletableDeferred<Unit>()
        whenever(lightningService.setPrimaryAddressType(any())).doSuspendableAnswer {
            step("node primary ${it.getArgument<AddressType>(0)}")
            saving.await()
        }

        val change = launch { sut.updateAddressType("taproot", listOf("taproot")) }
        runCurrent()
        try {
            assertTrue(sut.isChangingAddressType())
            change.cancel()
            runCurrent()
            assertTrue(sut.isChangingAddressType())
            assertTrue(sut.updateAddressType("legacy", listOf("legacy")).isFailure)
        } finally {
            saving.complete(Unit)
            change.join()
        }

        assertEquals("taproot", settings.value.selectedAddressType)
        assertEquals(listOf(TAPROOT, SEGWIT), loaded)
        assertFalse(sut.isChangingAddressType())
    }

    @Test
    fun `a caller that leaves does not end a change of the monitored types half way`() = test {
        startNode()
        val telling = CompletableDeferred<Unit>()
        whenever(lightningService.addAddressTypeToMonitor(any())).doSuspendableAnswer { telling.await() }

        val added = launch { sut.setMonitoring(TAPROOT, enabled = true) }
        runCurrent()
        added.cancel()
        telling.complete(Unit)
        added.join()
        assertEquals(listOf("nativeSegwit", "taproot"), settings.value.addressTypesToMonitor)
        assertEquals(listOf(SEGWIT, TAPROOT), loaded)

        val removing = CompletableDeferred<Unit>()
        whenever(lightningService.removeAddressTypeFromMonitor(any())).doSuspendableAnswer { removing.await() }
        val removed = launch { sut.setMonitoring(TAPROOT, enabled = false) }
        runCurrent()
        removed.cancel()
        removing.complete(Unit)
        removed.join()
        assertEquals(listOf("nativeSegwit"), settings.value.addressTypesToMonitor)
        assertEquals(listOf(SEGWIT), loaded)
        assertFalse(sut.isChangingAddressType())
    }

    @Test
    fun `a monitored type is added in the same order, and stays on when only the node refuses`() = test {
        startNode()

        assertTrue(sut.setMonitoring(TAPROOT, enabled = true).isSuccess)
        assertEquals(listOf("wallet add P2TR", "save", "node add P2TR"), steps)
        assertEquals(listOf("nativeSegwit", "taproot"), settings.value.addressTypesToMonitor)
        verify(starter).scanSoon()

        errors["node add P2PKH"] = IllegalStateException("refused")
        assertTrue(sut.setMonitoring(LEGACY, enabled = true).isSuccess)
        assertEquals(listOf("nativeSegwit", "taproot", "legacy"), settings.value.addressTypesToMonitor)
        assertEquals(listOf(SEGWIT, TAPROOT, LEGACY), loaded)

        // The wallet refuses and does not have it
        errors["wallet add P2SH"] = IllegalStateException("store busy")
        assertTrue(sut.setMonitoring(AddressType.P2SH, enabled = true).isFailure)
        assertEquals(listOf("nativeSegwit", "taproot", "legacy"), settings.value.addressTypesToMonitor)
    }

    @Test
    fun `a change of the address types that a wipe overtakes writes nothing for the next wallet`() = test {
        val next = SettingsData(
            selectedAddressType = "nativeSegwit",
            addressTypesToMonitor = listOf("nativeSegwit", "nestedSegwit", "legacy", "taproot"),
        )
        val changes = listOf<suspend () -> Result<Unit>>(
            { sut.updateAddressType("taproot", listOf("taproot")) },
            { sut.setMonitoring(TAPROOT, enabled = true) },
        )
        var answer: suspend () -> List<AddressType> = { emptyList() }
        whenever(backend.monitoredAddressTypes()).doSuspendableAnswer { answer() }
        for (call in changes) {
            for (error in listOf(null, IllegalStateException("closed"))) {
                monitor("nativeSegwit")
                loaded.clear()
                loaded += SEGWIT
                val changed = CompletableDeferred<Unit>()
                answer = {
                    changed.await()
                    error?.let { throw it }
                    loaded.toList()
                }
                val change = async { call() }
                runCurrent()

                sut.wipeStorage(0)
                // What a restore saves before it looks for coins
                settings.value = next
                changed.complete(Unit)

                assertTrue(change.await().isFailure)
                assertEquals(next, settings.value)
            }
        }
    }

    @Test
    fun `a wipe during the node's step leaves the next wallet's address types alone`() = test {
        startNode()
        val told = CompletableDeferred<Unit>()
        whenever(lightningService.setPrimaryAddressType(any())).doSuspendableAnswer {
            told.await()
            error("stopped")
        }
        assertWipeLeavesNextWalletAlone(told)
    }

    @Test
    fun `a wipe while the node takes a change of the address types ends it without a scan or a success`() = test {
        startNode()
        val told = CompletableDeferred<Unit>()
        doSuspendableAnswer { told.await() }.whenever(lightningService).setPrimaryAddressType(any())
        assertWipeLeavesNextWalletAlone(told)
    }

    @Test
    fun `a wipe while the node takes a monitored type ends the change without a scan or a success`() = test {
        startNode()
        val told = CompletableDeferred<Unit>()
        doSuspendableAnswer { told.await() }.whenever(lightningService).addAddressTypeToMonitor(any())
        assertWipeLeavesNextWalletAlone(told) { sut.setMonitoring(TAPROOT, enabled = true) }
    }

    @Test
    fun `a wipe during the way back leaves the next wallet's address types alone`() = test {
        startNode()
        errors["node primary P2TR"] = IllegalStateException("refused")
        val read = CompletableDeferred<Unit>()
        var reads = 0
        whenever(backend.monitoredAddressTypes()).doSuspendableAnswer {
            // The first two are of the change itself
            if (++reads > 2) read.await()
            loaded.toList()
        }
        assertWipeLeavesNextWalletAlone(read)
    }

    private suspend fun TestScope.assertWipeLeavesNextWalletAlone(
        held: CompletableDeferred<Unit>,
        call: suspend () -> Result<Unit> = { sut.updateAddressType("taproot", listOf("taproot")) },
    ) {
        val change = async { call() }
        runCurrent()
        assertFalse(change.isCompleted)

        sut.wipeStorage(0)
        val next = settings.value.copy(
            selectedAddressType = "legacy",
            addressTypesToMonitor = listOf("nativeSegwit", "legacy"),
        )
        settings.value = next
        steps.clear()
        held.complete(Unit)

        // Not the error of the node, which the screen would tell over the wipe
        assertIs<WalletReplacedError>(change.await().exceptionOrNull())
        assertEquals(next, settings.value)
        assertTrue(steps.none { it.startsWith("wallet") })
        verify(starter, never()).scanSoon()
    }

    @Test
    fun `a change of the address types that waited for the wallet through a wipe does not touch the next one`() = test {
        val opened = CompletableDeferred<Unit>()
        whenever(starter.ensureOpen(any())).doSuspendableAnswer { opened.await() }
        val change = async { sut.updateAddressType("taproot", listOf("taproot")) }
        runCurrent()

        sut.wipeStorage(0)
        steps.clear()
        opened.complete(Unit)

        assertTrue(change.await().isFailure)
        assertFalse(steps.any { it.startsWith("wallet") })
        assertEquals(listOf(SEGWIT), loaded)
    }

    @Test
    fun `no change of the address types is saved while a wipe runs`() = test {
        val before = settings.value
        sut.setWiping(true)

        assertTrue(sut.updateAddressType("taproot", listOf("taproot")).isFailure)
        assertTrue(sut.setMonitoring(TAPROOT, enabled = true).isFailure)

        assertEquals(before, settings.value)
        assertEquals(listOf(SEGWIT), loaded)
    }

    @Test
    fun `a type looked at before a wipe is not taken from the next wallet`() = test {
        val calls = listOf<suspend () -> Unit>(
            { sut.setMonitoring(TAPROOT, enabled = false) },
            { sut.pruneEmptyAddressTypesAfterRestore() },
        )
        for (call in calls) {
            startNode()
            monitor("nativeSegwit", "taproot")
            loaded.clear()
            loaded += listOf(SEGWIT, TAPROOT)
            val read = CompletableDeferred<Unit>()
            whenever(backend.balance(any())).doSuspendableAnswer {
                read.await()
                OnchainBalance(0uL, 0uL)
            }
            val change = launch { call() }
            runCurrent()

            sut.wipeStorage(0)
            read.complete(Unit)
            change.join()

            assertEquals(listOf("nativeSegwit", "taproot"), settings.value.addressTypesToMonitor)
            assertEquals(listOf(SEGWIT, TAPROOT), loaded)
        }
    }

    @Test
    fun `a type the node keeps is not put back into the settings of the next wallet`() = test {
        startNode()
        monitor("nativeSegwit", "taproot")
        loaded += TAPROOT
        val removed = CompletableDeferred<Unit>()
        whenever(lightningService.removeAddressTypeFromMonitor(any())).doSuspendableAnswer {
            removed.await()
            error("stopped")
        }
        val change = async { sut.setMonitoring(TAPROOT, enabled = false) }
        runCurrent()

        sut.wipeStorage(0)
        monitor("nativeSegwit")
        removed.complete(Unit)

        assertTrue(change.await().isFailure)
        assertEquals(listOf("nativeSegwit"), settings.value.addressTypesToMonitor)
    }

    @Test
    fun `an empty type is taken from the setting and the node first and from the wallet last`() = test {
        startNode()
        monitor("nativeSegwit", "taproot")
        loaded += TAPROOT

        assertTrue(sut.setMonitoring(TAPROOT, enabled = false).isSuccess)

        assertEquals(listOf("save", "node remove P2TR", "wallet remove P2TR"), steps.filterNot { "balance" in it })
        assertEquals(listOf("nativeSegwit"), settings.value.addressTypesToMonitor)
        assertEquals(listOf(SEGWIT), loaded)
    }

    @Test
    fun `a type the node keeps stays in the setting and in the wallet`() = test {
        startNode()
        monitor("nativeSegwit", "taproot")
        loaded += TAPROOT
        errors["node remove P2TR"] = IllegalStateException("refused")

        assertTrue(sut.setMonitoring(TAPROOT, enabled = false).isFailure)

        assertEquals(listOf("nativeSegwit", "taproot"), settings.value.addressTypesToMonitor)
        assertEquals(listOf(SEGWIT, TAPROOT), loaded)
    }

    @Test
    fun `a type that is needed, holds money or could hold some is not taken away`() = test {
        startNode()
        suspend fun refusal(type: AddressType) =
            assertNotNull(sut.setMonitoring(type, enabled = false).exceptionOrNull()?.message)

        monitor("nativeSegwit", "taproot", selected = "taproot")
        assertTrue("currently selected" in refusal(TAPROOT))
        assertTrue("Blocktank refunds" in refusal(SEGWIT))
        monitor("taproot", selected = "legacy")
        assertTrue("Native SegWit or Taproot" in refusal(TAPROOT))

        monitor("nativeSegwit", "taproot")
        balances[TAPROOT] = 1_000uL
        assertTrue("has balance" in refusal(TAPROOT))
        balances.clear()
        errors["balance P2TR"] = IllegalStateException("unreadable")
        assertTrue("verify" in refusal(TAPROOT))
        errors.clear()
        whenever(starter.isHistoryComplete()).thenReturn(false)
        assertIs<OnchainHistoryNotCompleteError>(sut.setMonitoring(TAPROOT, enabled = false).exceptionOrNull())

        assertTrue(steps.none { "remove" in it || it == "save" })
    }

    @Test
    fun `taking a type away waits for a node that starts and changes nothing when that takes too long`() = test {
        monitor("nativeSegwit", "taproot")
        loaded += TAPROOT
        sut.setInitNodeLifecycleState()

        val change = async { sut.setMonitoring(TAPROOT, enabled = false) }
        testScheduler.advanceTimeBy(29.seconds)
        runCurrent()
        assertFalse(change.isCompleted)
        testScheduler.advanceTimeBy(2.seconds)
        runCurrent()

        assertIs<NodeStillStartingError>(change.await().exceptionOrNull())
        assertEquals(listOf("nativeSegwit", "taproot"), settings.value.addressTypesToMonitor)
        assertEquals(listOf(SEGWIT, TAPROOT), loaded)
    }

    @Test
    fun `taking a type away goes on once the node that starts runs`() = test {
        monitor("nativeSegwit", "taproot")
        loaded += TAPROOT
        whenever(lightningService.node).thenReturn(mock())
        whenever(lightningService.start(anyOrNull(), any())).doSuspendableAnswer { delay(10.seconds) }
        val start = async { sut.start(shouldRetry = false) }
        runCurrent()

        val change = async { sut.setMonitoring(TAPROOT, enabled = false) }
        testScheduler.advanceTimeBy(9.seconds)
        runCurrent()
        assertFalse(change.isCompleted)
        assertEquals(listOf("nativeSegwit", "taproot"), settings.value.addressTypesToMonitor)

        assertTrue(change.await().isSuccess)
        assertTrue(start.await().isSuccess)
        assertEquals(listOf("nativeSegwit"), settings.value.addressTypesToMonitor)
        assertEquals(listOf(SEGWIT), loaded)
        assertEquals(listOf("node remove P2TR", "wallet remove P2TR"), steps.filter { "remove" in it })
    }

    @Test
    fun `taking a type away that is cancelled while it waits changes nothing and blocks no later change`() = test {
        monitor("nativeSegwit", "taproot")
        loaded += TAPROOT
        sut.setInitNodeLifecycleState()

        val change = async { sut.setMonitoring(TAPROOT, enabled = false) }
        testScheduler.advanceTimeBy(5.seconds)
        runCurrent()
        change.cancelAndJoin()
        testScheduler.advanceTimeBy(60.seconds)
        runCurrent()

        assertTrue(steps.none { "remove" in it || it == "save" })
        assertEquals(listOf("nativeSegwit", "taproot"), settings.value.addressTypesToMonitor)
        assertEquals(listOf(SEGWIT, TAPROOT), loaded)
        assertIs<NodeStillStartingError>(sut.setMonitoring(TAPROOT, enabled = false).exceptionOrNull())
    }

    @Test
    fun `a change made while the node is built is told to it before it counts as running`() = test {
        var node: Node? = null
        whenever(lightningService.node).thenAnswer { node }
        whenever(lightningService.setup(any(), anyOrNull())).doSuspendableAnswer { node = mock() }
        whenever(lightningService.start(anyOrNull(), any())).doSuspendableAnswer {
            // The node was built with the types of before
            assertTrue(sut.updateAddressType("taproot", listOf("taproot")).isSuccess)
            steps.clear()
        }
        var stateWhenTold: NodeLifecycleState? = null
        whenever(lightningService.setPrimaryAddressType(any())).doSuspendableAnswer {
            step("node primary ${it.getArgument<AddressType>(0)}")
            stateWhenTold = sut.lightningState.value.nodeLifecycleState
        }

        assertTrue(sut.start(shouldRetry = false).isSuccess)

        assertEquals(listOf("node primary P2TR"), steps)
        assertEquals(NodeLifecycleState.Starting, stateWhenTold)
        assertEquals(NodeLifecycleState.Running, sut.lightningState.value.nodeLifecycleState)
    }

    @Test
    fun `after a restore the empty types go, and the ones that are needed or hold money stay`() = test {
        startNode()
        monitor("nativeSegwit", "taproot", "legacy", "nestedSegwit")
        loaded += listOf(TAPROOT, LEGACY, AddressType.P2SH)
        balances[LEGACY] = 5_000uL

        assertTrue(sut.pruneEmptyAddressTypesAfterRestore())

        assertEquals(listOf("nativeSegwit", "legacy"), settings.value.addressTypesToMonitor)
        assertEquals(listOf(SEGWIT, LEGACY), loaded)

        monitor("nativeSegwit", "taproot", selected = "taproot")
        assertTrue(sut.pruneEmptyAddressTypesAfterRestore())
        assertEquals(listOf("nativeSegwit", "taproot"), settings.value.addressTypesToMonitor)
    }

    @Test
    fun `no type is pruned while the node has a channel or does not tell, and the user can change them`() = test {
        monitor("nativeSegwit", "taproot", "legacy")
        loaded += listOf(TAPROOT, LEGACY)
        val types = settings.value.addressTypesToMonitor

        // The node does not run
        assertFalse(sut.pruneEmptyAddressTypesAfterRestore())

        startNode()
        for (channels in listOf(listOf<ChannelDetails>(mock()), null)) {
            whenever(lightningService.channels).thenReturn(channels)
            assertFalse(sut.pruneEmptyAddressTypesAfterRestore())
        }
        assertEquals(types, settings.value.addressTypesToMonitor)
        assertEquals(emptyList(), steps)
        assertTrue(sut.setMonitoring(LEGACY, enabled = false).isSuccess)
        assertEquals(listOf("nativeSegwit", "taproot"), settings.value.addressTypesToMonitor)

        // The last channel is gone
        whenever(lightningService.channels).thenReturn(emptyList())
        assertTrue(sut.pruneEmptyAddressTypesAfterRestore())
        assertEquals(listOf("nativeSegwit"), settings.value.addressTypesToMonitor)
    }

    @Test
    fun `no type is pruned while money of a closed channel is on its way`() = test {
        startNode()
        monitor("nativeSegwit", "taproot")
        loaded += TAPROOT
        val claim = mock<LightningBalance>()
        val sweep = PendingSweepBalance.BroadcastAwaitingConfirmation("channel", 7u, "ABCD", 9_000uL)
        val closing = listOf(
            mock<BalanceDetails> {
                on { lightningBalances } doReturn listOf(claim)
                on { pendingBalancesFromChannelClosures } doReturn emptyList()
            },
            mock<BalanceDetails> {
                on { lightningBalances } doReturn emptyList()
                on { pendingBalancesFromChannelClosures } doReturn listOf(sweep)
            },
            null,
        )
        for (balances in closing) {
            whenever(lightningService.balances).thenReturn(balances)
            assertFalse(sut.pruneEmptyAddressTypesAfterRestore())
        }
        // A close that begins while the wallet syncs
        whenever(lightningService.balances).thenReturn(noNodeBalances, closing.first())
        assertFalse(sut.pruneEmptyAddressTypesAfterRestore())
        assertEquals(emptyList(), steps)

        whenever(lightningService.balances).thenReturn(noNodeBalances)
        assertTrue(sut.pruneEmptyAddressTypesAfterRestore())
        assertEquals(listOf("nativeSegwit"), settings.value.addressTypesToMonitor)
    }

    @Test
    fun `the money of the last channel is looked for by a sync that began after it was gone`() = test {
        startNode()
        monitor("nativeSegwit", "taproot")
        loaded += TAPROOT
        // The first sync is one that already ran and does not know the close, the second one finds its money
        var syncs = 0
        whenever(starter.sync(any())).doSuspendableAnswer {
            if (++syncs == 2) balances[TAPROOT] = 9_000uL
            Result.success(Unit)
        }

        assertTrue(sut.pruneEmptyAddressTypesAfterRestore())

        assertEquals(listOf("nativeSegwit", "taproot"), settings.value.addressTypesToMonitor)
    }

    @Test
    fun `no type is pruned after a sync that failed, and the user can change them during it`() = test {
        startNode()
        monitor("nativeSegwit", "taproot", "legacy")
        loaded += listOf(TAPROOT, LEGACY)
        var change: Result<Unit>? = null
        whenever(starter.sync(any())).doSuspendableAnswer {
            if (change == null) change = sut.setMonitoring(LEGACY, enabled = false)
            Result.failure(AppError("offline"))
        }

        assertFalse(sut.pruneEmptyAddressTypesAfterRestore())

        assertTrue(assertNotNull(change).isSuccess)
        assertEquals(listOf("nativeSegwit", "taproot"), settings.value.addressTypesToMonitor)
    }

    @Test
    fun `no type is pruned before the history is complete, and the caller asks again`() = test {
        startNode()
        monitor("nativeSegwit", "taproot")
        whenever(starter.isHistoryComplete()).thenReturn(false)
        assertFalse(sut.pruneEmptyAddressTypesAfterRestore())

        // It was complete before the wait for the node and is not any more
        whenever(starter.isHistoryComplete()).thenReturn(true, false)
        assertFalse(sut.pruneEmptyAddressTypesAfterRestore())

        assertEquals(emptyList(), steps)
    }

    @Test
    fun `pruning keeps what the settings gained meanwhile, and nothing changes the types beside it`() = test {
        startNode()
        monitor("nativeSegwit", "taproot", "legacy")
        loaded += listOf(TAPROOT, LEGACY)
        var change: Result<Unit>? = null
        whenever(backend.balance(eq(OnchainAccount(LEGACY)))).doSuspendableAnswer {
            change = sut.setMonitoring(AddressType.P2SH, enabled = true)
            settings.value = settings.value.copy(selectedAddressType = "taproot")
            OnchainBalance(0uL, 0uL)
        }

        assertTrue(sut.pruneEmptyAddressTypesAfterRestore())

        assertTrue(assertNotNull(change).isFailure)
        assertEquals(listOf("nativeSegwit", "taproot"), settings.value.addressTypesToMonitor)
        assertEquals(listOf(SEGWIT, TAPROOT), loaded)
    }

    // endregion

    // region start of the node, and what it still tells

    @Test
    fun `the wallet opens before the node starts, and a call of the node waits meanwhile`() = test {
        whenever(lightningService.node).thenReturn(mock())
        val opened = CompletableDeferred<Unit>()
        whenever(starter.ensureOpen(any())).doSuspendableAnswer { opened.await() }

        val start = async { sut.start(shouldRetry = false) }
        runCurrent()
        try {
            assertEquals(emptyList(), steps)
            assertEquals(NodeLifecycleState.Initializing, sut.lightningState.value.nodeLifecycleState)
        } finally {
            opened.complete(Unit)
        }

        assertTrue(start.await().isSuccess)
        assertEquals(listOf("node start"), steps)
        inOrder(starter, lightningService) {
            verify(starter).beforeNodeStarts(0)
            verify(lightningService).start(anyOrNull(), any())
            verify(starter).afterNodeStarted()
        }
    }

    @Test
    fun `an update whose node does not start is no wallet setup, a restore is`() = test {
        whenever(lightningService.node).thenReturn(mock())
        whenever(lightningService.start(anyOrNull(), any())).thenAnswer { error("fee rates timed out") }
        val setups = mutableListOf<Boolean>()
        val states = launch(start = CoroutineStart.UNDISPATCHED) {
            sut.lightningState.collect { setups += it.isSettingUpWallet }
        }

        val start = async { sut.start() }
        runCurrent()
        // Between the two tries a call still waits for the node
        assertEquals(NodeLifecycleState.Initializing, sut.lightningState.value.nodeLifecycleState)
        assertTrue(start.await().isFailure)

        assertIs<NodeLifecycleState.ErrorStarting>(sut.lightningState.value.nodeLifecycleState)
        assertFalse(true in setups)

        sut.setInitNodeLifecycleState()
        assertTrue(sut.lightningState.value.isSettingUpWallet)
        val retry = async { sut.start() }
        runCurrent()
        assertTrue(sut.lightningState.value.isSettingUpWallet)
        assertTrue(retry.await().isFailure)
        states.cancel()
    }

    @Test
    fun `a stop that comes while the wallet opens keeps the node off, one before the start does not`() = test {
        sut.stop()
        val opened = CompletableDeferred<Unit>()
        whenever(starter.ensureOpen(any())).doSuspendableAnswer { opened.await() }
        val start = async { sut.start(shouldRetry = false) }
        runCurrent()
        try {
            sut.stop()
        } finally {
            opened.complete(Unit)
        }

        assertIs<NodeStartYieldedToStopError>(start.await().exceptionOrNull())
        assertFalse("node start" in steps)

        assertTrue(sut.start(shouldRetry = false).isSuccess)
        assertTrue("node start" in steps)
    }

    @Test
    fun `a start that is cancelled while the wallet opens leaves the state it found`() = test {
        whenever(starter.ensureOpen(any())).doSuspendableAnswer { awaitCancellation() }
        val before = sut.lightningState.value.nodeLifecycleState

        val start = launch(start = CoroutineStart.UNDISPATCHED) { sut.start(shouldRetry = false) }
        runCurrent()
        start.cancel()
        start.join()

        assertEquals(before, sut.lightningState.value.nodeLifecycleState)
        assertEquals(emptyList(), steps)
    }

    @Test
    fun `what the node tells of on-chain payments reaches nobody`() = test {
        startNode()
        val told = mutableListOf<Any>()
        val updates = launch { sut.nodeEventUpdates.collect { told += it } }
        runCurrent()
        val handler = assertNotNull(ldkHandler)

        handler(Event.OnchainTransactionReceived("aa", mock()))
        handler(Event.OnchainTransactionConfirmed("aa", "hash", 1u, 0uL, mock()))
        handler(Event.OnchainTransactionReplaced("aa", listOf("bb")))
        handler(Event.OnchainTransactionReorged("aa"))
        handler(Event.OnchainTransactionEvicted("aa"))
        runCurrent()
        assertEquals(emptyList(), told)

        handler(Event.ProbeSuccessful("id", "hash", null))
        runCurrent()
        assertEquals(1, told.size)
        updates.cancel()
    }

    @Test
    fun `savings are read while the node is stopped, and the node's numbers only while it runs`() = test {
        val node = mock<BalanceDetails>()
        whenever(lightningService.balances).thenReturn(node)
        whenever(backend.balance()).thenReturn(OnchainBalance(5_000uL, 4_000uL))
        assertEquals(OnchainBalance(5_000uL, 4_000uL), sut.getSavingsReading())
        assertNull(sut.getNodeBalances())

        startNode()
        assertEquals(node, sut.getNodeBalances())

        whenever(backend.balance()).doSuspendableAnswer { throw OnchainWalletNotOpen() }
        assertNull(sut.getSavingsReading())
    }

    @Test
    fun `the sweeps the node told of are named by txid from memory`() = test {
        startNode()
        val sweep = PendingSweepBalance.BroadcastAwaitingConfirmation("channel", 7u, "ABCD", 9_000uL)
        val balances = mock<BalanceDetails> { on { pendingBalancesFromChannelClosures } doReturn listOf(sweep) }
        whenever(lightningService.balances).thenReturn(balances)

        assertEquals(emptyMap(), sut.knownSweepChannels())
        sut.getNodeBalances()
        whenever(lightningService.balances).thenReturn(null)
        assertEquals(mapOf("abcd" to "channel"), sut.knownSweepChannels())
        verify(lightningService, times(1)).balances
    }

    @Test
    fun `the watched indexes count only after a sync in this run that did not fail`() = test {
        whenever(backend.watchedReceiveIndexes()).thenReturn(mapOf(SEGWIT to 7u))
        readiness.update { it.copy(lastSyncAt = null) }
        assertEquals(emptyMap(), sut.watchedReceiveIndexes())

        readiness.update { it.copy(lastSyncAt = Instant.fromEpochSeconds(1)) }
        assertEquals(mapOf(SEGWIT to 7u), sut.watchedReceiveIndexes())

        readiness.update { it.copy(isLastSyncFailed = true) }
        assertEquals(emptyMap(), sut.watchedReceiveIndexes())
        readiness.update { it.copy(isLastSyncFailed = false) }
        whenever(backend.watchedReceiveIndexes()).doSuspendableAnswer { throw OnchainWalletNotOpen() }
        assertEquals(emptyMap(), sut.watchedReceiveIndexes())
    }

    @Test
    fun `the node is left alone when the wallet cannot use a new server`() = test {
        startNode()
        val refusal = IllegalStateException("wrong network")
        whenever(starter.changeServer(any(), any())).thenReturn(Result.failure(refusal))

        assertEquals(refusal, sut.restartWithElectrumServer(SERVER).exceptionOrNull())

        verify(starter).changeServer(eq(SERVER), any())
        verifyBlocking(lightningService, never()) { stop() }
        assertEquals(emptyList(), steps)
    }

    // endregion

    // region the maximum

    private fun quote(recipientSats: ULong, feeSats: ULong = 500uL) =
        OnchainSendAllQuote(feeSats, recipientSats, leftOutInputs = 0u, leftOutSats = 0uL)

    @Test
    fun `the maximum is what the quote delivers, of the coins the user picked and never of others`() = test {
        val picked = listOf(COIN)
        whenever(backend.quoteSendAll(any(), any(), anyOrNull())).thenReturn(quote(79_000uL))
        whenever(backend.quoteSendAll(ADDRESS, 20uL, picked.map { it.outpoint })).thenReturn(quote(59_000uL))
        suspend fun maximum(picked: List<OnchainUtxo>?, isTransfer: Boolean = false) =
            sut.quoteMaxSend(ADDRESS, TransactionSpeed.Fast, RATES, picked, isTransfer).getOrThrow().recipientAmountSats

        settings.value = settings.value.copy(coinSelectAuto = false)
        assertEquals(59_000uL, maximum(picked))
        assertEquals(79_000uL, maximum(picked, isTransfer = true))
        assertEquals(79_000uL, maximum(null))

        settings.value = settings.value.copy(coinSelectAuto = true)
        assertEquals(79_000uL, maximum(picked))
    }

    @Test
    fun `the maximum is zero while nothing can be sent, and unknown when the quote fails`() = test {
        suspend fun maximum() = sut.quoteMaxSend(ADDRESS, TransactionSpeed.Fast, RATES)
        whenever(backend.quoteSendAll(any(), any(), anyOrNull())).thenReturn(quote(79_000uL))

        assertEquals(79_000uL, maximum().getOrThrow().recipientAmountSats)

        readiness.update { it.copy(phase = OnchainWalletPhase.CatchingUp) }
        assertEquals(0uL, maximum().getOrThrow().recipientAmountSats)
        readiness.update { it.copy(phase = OnchainWalletPhase.Ready) }

        whenever(backend.quoteSendAll(any(), any(), anyOrNull()))
            .doSuspendableAnswer { throw OnchainWalletException.InsufficientFunds() }
        assertEquals(0uL, maximum().getOrThrow().recipientAmountSats)

        whenever(backend.quoteSendAll(any(), any(), anyOrNull())).doSuspendableAnswer { error("store busy") }
        assertTrue(maximum().isFailure)
    }

    /** Sends [sats] as a maximum and returns what the wallet was asked to prepare. */
    private suspend fun sendMax(
        sats: ULong,
        preparedSats: ULong = sats,
        picked: List<OnchainUtxo>? = null,
        isTransfer: Boolean = false,
        isMaxAmount: Boolean = true,
    ): Pair<String?, Result<OnchainSendOutcome>> {
        var asked: String? = null
        val attempt = OnchainSendAttempt(
            walletId = "wallet", attemptId = "attempt", requestId = null, orderId = null, address = ADDRESS,
            amountSats = sats, isMaxAmount = isMaxAmount, feeRateSatsPerVByte = 20uL, isTransfer = isTransfer,
            channelId = null, tags = emptyList(),
        )
        whenever(preActivityMetadataRepo.addPreActivityMetadata(any())).thenReturn(Result.success(Unit))
        whenever(
            attemptStore.admit(
                any(), anyOrNull(), anyOrNull(), any(), any(), any(), any(), any(),
                anyOrNull(), any(), anyOrNull(), any(), anyOrNull(), contactPublicKey = anyOrNull(),
            ),
        ).thenReturn(attempt)
        whenever(attemptStore.broadcastPreparedCandidate(any(), any(), any(), any()))
            .doSuspendableAnswer { (it.getArgument<suspend (suspend () -> Unit) -> OnchainSendOutcome>(3))({}) }
        whenever(attemptStore.recordOutcome(any(), any(), any()))
            .thenReturn(attempt.copy(evidence = OnchainSendEvidence.Accepted, txid = "txid"))
        val prepared = PreparedOnchainSend(
            OnchainPreparedReceipt("txid", (picked ?: listOf(COIN)).map { it.outpoint }, ADDRESS, preparedSats, 500uL),
        ) {
            it()
            OnchainSendOutcome.Accepted("txid")
        }
        whenever(backend.prepareSendAll(any(), any(), anyOrNull(), any(), anyOrNull())).doSuspendableAnswer {
            asked = "all of ${it.getArgument<List<OnchainOutpoint>?>(2)?.size}"
            prepared
        }
        whenever(backend.prepareSend(any(), any(), any(), anyOrNull(), any(), anyOrNull())).doSuspendableAnswer {
            asked = "${it.arguments[1]}"
            prepared
        }
        val result = sut.sendOnChain(
            ADDRESS,
            sats,
            speed = TransactionSpeed.Fast,
            feeRates = RATES,
            utxosToSpend = picked,
            isMaxAmount = isMaxAmount,
            isTransfer = isTransfer,
        )
        return asked to result
    }

    @Test
    fun `a confirmed maximum empties the wallet only while it is the maximum, and needs no node or sync`() = test {
        settings.value = settings.value.copy(coinSelectAuto = false)
        whenever(backend.quoteSendAll(any(), any(), anyOrNull())).thenReturn(quote(99_000uL))

        val (asked, result) = sendMax(99_000uL)
        assertTrue(result.isSuccess, "${result.exceptionOrNull()}")
        assertEquals("all of null", asked)
        verifyBlocking(starter) { ensureOpen() }
        verify(starter).afterOwnTransaction()
        verifyBlocking(lightningService, never()) { sync() }
    }

    @Test
    fun `money that came in since is not swept, and a failed quote sends the fixed amount`() = test {
        settings.value = settings.value.copy(coinSelectAuto = false)
        whenever(backend.quoteSendAll(any(), any(), anyOrNull())).thenReturn(quote(149_000uL))
        assertEquals("99000", sendMax(99_000uL).first)

        whenever(backend.quoteSendAll(any(), any(), anyOrNull())).doSuspendableAnswer { error("no quote") }
        assertEquals("99000", sendMax(99_000uL).first)
    }

    @Test
    fun `a maximum that shrank sends nothing, names the new amount and looks at the wallet again`() = test {
        settings.value = settings.value.copy(coinSelectAuto = false)
        whenever(backend.quoteSendAll(any(), any(), anyOrNull())).thenReturn(quote(60_000uL))

        val (asked, result) = sendMax(99_000uL)

        assertNull(asked)
        val error = assertIs<OnchainSendNotDispatchedError>(result.exceptionOrNull())
        assertEquals(60_000uL, assertIs<OnchainSendChangedError>(error.cause).newAmountSats)
        verify(starter).requestSync(OnchainSyncReason.SEND_REFUSED)
        verify(starter, never()).afterOwnTransaction()
    }

    @Test
    fun `a sweep that was prepared with another amount than the confirmed one is not sent`() = test {
        settings.value = settings.value.copy(coinSelectAuto = false)
        whenever(backend.quoteSendAll(any(), any(), anyOrNull())).thenReturn(quote(99_000uL))

        for (preparedSats in listOf(98_000uL, 149_000uL)) {
            val failure = sendMax(99_000uL, preparedSats).second.exceptionOrNull()
            val error = assertIs<OnchainSendNotDispatchedError>(failure)
            assertEquals(preparedSats, assertIs<OnchainSendChangedError>(error.cause).newAmountSats)
        }
        verifyBlocking(attemptStore, never()) { broadcastPreparedCandidate(any(), any(), any(), any()) }
    }

    @Test
    fun `a maximum of picked coins spends those, and a transfer names none`() = test {
        settings.value = settings.value.copy(coinSelectAuto = false)
        whenever(backend.quoteSendAll(any(), any(), anyOrNull())).thenReturn(quote(99_000uL))

        assertEquals("all of 1", sendMax(99_000uL, picked = listOf(COIN)).first)
        assertEquals("all of null", sendMax(99_000uL, picked = listOf(COIN), isTransfer = true).first)

        settings.value = settings.value.copy(coinSelectAuto = true)
        assertEquals("all of null", sendMax(99_000uL, picked = listOf(COIN)).first)
    }

    @Test
    fun `a fixed amount is priced and sent while the wallet is too large for a quote of everything`() = test {
        settings.value = settings.value.copy(coinSelectAuto = false)
        whenever(backend.quoteSendAll(any(), any(), anyOrNull()))
            .doSuspendableAnswer { throw OnchainWalletException.TransactionTooLarge() }
        // As the wallet answers when it is told to spend every coin
        whenever(backend.totalFee(any(), any(), any(), any()))
            .doSuspendableAnswer { throw OnchainWalletException.TransactionTooLarge() }
        whenever(backend.totalFee(any(), any(), any(), isNull())).thenReturn(300uL)

        val fee = sut.calculateTotalFee(99_000uL, ADDRESS, TransactionSpeed.Fast, null, RATES, allowFallback = false)
        assertEquals(300uL, fee.getOrThrow())
        // A typed amount, and what pays an order or a Spark deposit
        for (isTransfer in listOf(false, true)) {
            val (asked, result) = sendMax(99_000uL, isTransfer = isTransfer, isMaxAmount = false)
            assertEquals("99000", asked)
            assertTrue(result.isSuccess, "${result.exceptionOrNull()}")
        }
    }

    @Test
    fun `consolidating leaves the choice to the wallet when the coins do not fit one transaction`() = test {
        settings.value = settings.value.copy(
            coinSelectAuto = true,
            coinSelectPreference = CoinSelectionPreference.Consolidate,
        )
        val coins = listOf(COIN, OTHER_COIN)
        whenever(backend.spendableOutputs()).thenReturn(coins)
        whenever(backend.totalFee(any(), any(), any(), anyOrNull())).thenReturn(300uL)
        assertEquals(coins, sut.determineUtxosToSpend(1_000uL, 10uL, ADDRESS))

        val refusals =
            listOf(OnchainWalletException.TransactionTooLarge(), OnchainWalletException.TooManyUnconfirmedAncestors())
        for (refusal in refusals) {
            whenever(backend.totalFee(any(), any(), any(), anyOrNull())).doSuspendableAnswer { throw refusal }
            assertNull(sut.determineUtxosToSpend(1_000uL, 10uL, ADDRESS))
        }
    }

    /** A dropped payment to [ADDRESS] that spent [COIN], which is spendable again. */
    private suspend fun droppedWithCoin() {
        entries += OnchainPendingBroadcastEntry(
            "dropped",
            OnchainPendingBroadcastEntry.State.DROPPED,
            OnchainPendingBroadcastEntry.Kind.SEND,
            141uL,
            null,
            Instant.fromEpochSeconds(1),
        )
        val outputs = listOf(OnchainSpender.Output(ADDRESS, 1_000uL))
        stored["dropped"] = OnchainStoredTransaction(listOf(COIN.outpoint), outputs)
        whenever(backend.spendableOutputs()).thenReturn(listOf(COIN, OTHER_COIN))
    }

    @Test
    fun `automatic coins leave out those of a dropped payment while the others can pay`() = test {
        settings.value = settings.value.copy(coinSelectAuto = true)
        droppedWithCoin()
        val asked = mutableListOf<List<OnchainOutpoint>?>()
        whenever(backend.selectUtxos(any(), any(), any(), anyOrNull())).doSuspendableAnswer {
            val from = it.getArgument<List<OnchainOutpoint>?>(3)
            asked += from
            if (from != null && it.arguments[0] == 55_000L) throw OnchainWalletException.InsufficientFunds()
            listOf(COIN, OTHER_COIN).filter { coin -> from == null || coin.outpoint in from }
        }
        val others = listOf(OTHER_COIN.outpoint)

        assertEquals(listOf(OTHER_COIN), sut.determineUtxosToSpend(1_000uL, 10uL, "bcrt1qnew"))
        assertEquals(listOf<List<OnchainOutpoint>?>(others), asked)

        // The others do not cover it
        asked.clear()
        assertEquals(listOf(COIN, OTHER_COIN), sut.determineUtxosToSpend(55_000uL, 10uL, "bcrt1qnew"))
        assertEquals(listOf(others, null), asked)

        // The wallet pays this address only with a coin of the dropped payment
        asked.clear()
        assertEquals(listOf(COIN, OTHER_COIN), sut.determineUtxosToSpend(1_000uL, 10uL, ADDRESS.uppercase()))
        assertEquals(listOf<List<OnchainOutpoint>?>(null), asked)

        // Nothing is left out for a payment that is not dropped, or that cannot be read
        asked.clear()
        entries[0] = entries[0].copy(state = OnchainPendingBroadcastEntry.State.UNKNOWN)
        sut.determineUtxosToSpend(1_000uL, 10uL, "bcrt1qnew")
        errors["entries"] = IllegalStateException("store")
        sut.determineUtxosToSpend(1_000uL, 10uL, "bcrt1qnew")
        assertEquals(listOf<List<OnchainOutpoint>?>(null, null), asked)
    }

    @Test
    fun `a replacing payment takes the named coins first, then confirmed ones, then the others`() = test {
        fun utxo(txid: String, sats: ULong, isConfirmed: Boolean) =
            OnchainUtxo(OnchainOutpoint(txid, 0u), sats, isConfirmed)

        val first = utxo("a1", 100uL, isConfirmed = false)
        val second = utxo("a2", 4_000uL, isConfirmed = true)
        val confirmed = utxo("c1", 5_000uL, isConfirmed = true)
        val unconfirmed = utxo("u1", 90_000uL, isConfirmed = false)
        val coins = listOf(unconfirmed, confirmed, second, first)
        settings.value = settings.value.copy(coinSelectAuto = true)
        whenever(backend.spendableOutputs()).thenReturn(coins)
        var minimum = 0uL
        whenever(backend.totalFee(any(), any(), any(), anyOrNull())).doSuspendableAnswer {
            val asked = it.getArgument<List<OnchainOutpoint>>(3)
            val sats = coins.filter { coin -> coin.outpoint in asked }.sumOf { coin -> coin.valueSats }
            if (sats < it.getArgument<Long>(1).toULong() + 300uL) throw OnchainWalletException.InsufficientFunds()
            if (minimum > 0uL) throw OnchainWalletException.ReplacementFeeTooLow(minimum)
            300uL
        }
        val named = listOf(first, second).map { it.outpoint }
        suspend fun picked(sats: ULong, toReplace: List<OnchainOutpoint> = named) =
            sut.determineUtxosToSpend(sats, 10uL, "bcrt1qnew", toReplace)?.toSet()

        // Whatever a coin is worth, and no more than needed
        assertEquals(setOf(first, second), picked(1_000uL))
        assertEquals(setOf(first, second, confirmed), picked(4_000uL))
        assertEquals(setOf(first, second, confirmed, unconfirmed), picked(9_000uL))
        // Too low a rate says nothing about the amount
        minimum = 1_001uL
        assertEquals(setOf(first, second), picked(1_000uL))
        assertEquals(setOf(second), picked(1_000uL, listOf(second.outpoint, OnchainOutpoint("gone", 0u))))

        settings.value = settings.value.copy(coinSelectPreference = CoinSelectionPreference.Consolidate)
        assertEquals(setOf(first, second, confirmed), picked(1_000uL))
    }

    @Test
    fun `consolidating leaves out the coins of a dropped payment while the others can pay`() = test {
        settings.value = settings.value.copy(
            coinSelectAuto = true,
            coinSelectPreference = CoinSelectionPreference.Consolidate,
        )
        droppedWithCoin()
        whenever(backend.totalFee(any(), any(), any(), anyOrNull())).thenReturn(300uL)

        assertEquals(listOf(OTHER_COIN), sut.determineUtxosToSpend(49_700uL, 10uL, "bcrt1qnew"))
        assertEquals(listOf(COIN, OTHER_COIN), sut.determineUtxosToSpend(49_701uL, 10uL, "bcrt1qnew"))
        assertEquals(listOf(COIN, OTHER_COIN), sut.determineUtxosToSpend(1_000uL, 10uL, ADDRESS))
    }

    @Test
    fun `coins that cannot be picked are the wallet's choice, and a send that was left picks none`() = test {
        settings.value = settings.value.copy(
            coinSelectAuto = true,
            coinSelectPreference = CoinSelectionPreference.Consolidate,
        )
        doSuspendableAnswer { throw OnchainWalletException.Connection("refused") }.whenever(backend).spendableOutputs()
        assertNull(sut.determineUtxosToSpend(1_000uL, 10uL, ADDRESS))

        doSuspendableAnswer { throw CancellationException("left") }.whenever(backend).spendableOutputs()
        assertFailsWith<CancellationException> { sut.determineUtxosToSpend(1_000uL, 10uL, ADDRESS) }
    }

    // endregion
}
