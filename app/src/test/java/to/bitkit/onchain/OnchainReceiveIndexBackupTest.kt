package to.bitkit.onchain

import com.synonym.bitkitcore.AddressType
import com.synonym.bitkitcore.OnchainAddressType
import com.synonym.bitkitcore.OnchainKeychainKind
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.mockito.Mockito.mockingDetails
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verifyBlocking
import org.mockito.kotlin.whenever
import to.bitkit.data.SettingsData
import to.bitkit.data.SettingsStore
import to.bitkit.data.WatchOnlyAccountStore
import to.bitkit.data.entities.TransferEntity
import to.bitkit.data.keychain.Keychain
import to.bitkit.di.json
import to.bitkit.models.WalletBackupV1
import to.bitkit.test.BaseUnitTest
import to.bitkit.test.InMemoryDataStore
import to.bitkit.test.idleOnchainEventPump
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.ExperimentalTime

/** After a restore no address that this app handed out before is handed out again. */
@OptIn(ExperimentalTime::class)
class OnchainReceiveIndexBackupTest : BaseUnitTest() {
    private companion object {
        const val MNEMONIC =
            "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about"
        val SEGWIT = OnchainAccount(AddressType.P2WPKH)
        val TAPROOT = OnchainAccount(AddressType.P2TR)
    }

    @get:Rule(order = 1)
    val tempFolder = TemporaryFolder()

    private val keychain = mock<Keychain>()
    private val settingsStore = mock<SettingsStore>()
    private val watchOnlyAccountStore = mock<WatchOnlyAccountStore>()
    private val core = mock<OnchainWalletCore>()
    private val reader = mock<OnchainLdkIndexReader>()
    private val pump = idleOnchainEventPump()
    private val floorStore = OnchainRevealFloorStore(InMemoryDataStore(OnchainRevealFloorData()))
    private val createdMark by lazy { createdMarkIn(tempFolder) }
    private var reserved = emptyMap<AddressType, UInt>()
    private var nodeIndex: UInt? = null
    private var hasStore = false
    private var hasDetails = true
    private lateinit var wallet: FakeWallet
    private lateinit var sut: OnchainWalletService

    @Before
    fun setUp() {
        whenever(keychain.loadString(Keychain.Key.BIP39_MNEMONIC.name)).thenReturn(MNEMONIC)
        whenever(settingsStore.data).thenReturn(MutableStateFlow(SettingsData()))
        whenever { watchOnlyAccountStore.load() }.thenReturn(emptyList())
        whenever(core.storagePath(any())).thenReturn("/no_backup/onchain/regtest/wallet0")
        whenever(core.storeExists(any())).thenAnswer { hasStore }
        whenever { core.open(any(), anyOrNull(), any(), any(), any()) }.thenAnswer {
            hasStore = true
            wallet.mock
        }
        whenever { reader.read(any(), any(), any(), anyOrNull()) }.thenAnswer {
            it.getArgument<List<String>>(1).map { suffix ->
                OnchainLdkRevealIndex(suffix, nodeIndex.takeIf { suffix == "native_segwit" })
            }
        }
        // The payments a scan finds are listed as "paid-<index>", and a send of the coin of one as "spent-<index>"
        whenever { pump.storedTransaction(any()) }.thenAnswer {
            val txid = it.getArgument<String>(0)
            if (txid.startsWith("spent-")) {
                val coin = OnchainOutpoint("paid-${txid.substringAfter("spent-")}", 0u)
                val payee = OnchainSpender.Output("payee", 900uL)
                return@thenAnswer OnchainStoredTransaction(listOf(coin), listOf(payee))
            }
            val index = txid.substringAfter("paid-").toUInt()
            val output = OnchainSpender.Output(FakeWallet.watchedAddress(index), 1_000uL)
            OnchainStoredTransaction(emptyList(), listOf(output)).takeIf { hasDetails }
        }
        sut = service()
    }

    private fun service() = OnchainWalletService(
        ioDispatcher = testDispatcher,
        keychain = keychain,
        settingsStore = settingsStore,
        watchOnlyAccountStore = watchOnlyAccountStore,
        floorStore = floorStore,
        createdMark = createdMark,
        core = core,
        ldkIndexReader = reader,
        reservedIndexes = { reserved },
        pump = pump,
        clock = Clock.System,
    )

    private suspend fun record() = checkNotNull(floorStore.load(0))

    private suspend fun floor(account: OnchainAccount = SEGWIT) = record().floorOf(account)

    /** A wallet that was wiped, restored with the [backup] and opened. */
    private suspend fun restore(vararg backup: Pair<AddressType, UInt>) {
        wallet = FakeWallet.create(listOf(OnchainAddressType.NATIVE_SEGWIT))
        sut.wipeForSeed(0, isRestored = true)
        hasStore = false
        floorStore.update(0) { it?.withBackupIndexes(backup.toMap()) }
        sut.open(0)
    }

    /** What the receive screen shows. */
    private suspend fun addressWait() = OnchainReadiness().also { it.set(sut.facts()) }.state.value.addressWait()

    private suspend fun syncAndScan() {
        sut.sync()
        assertTrue(sut.runOwedScan())
    }

    // As the starter does after a sync, and the scan is followed by one
    private suspend fun syncAndLook() {
        sut.sync()
        sut.recordPaidIndexes()
    }

    private fun detailReads() = mockingDetails(pump).invocations
        .count { it.method.name.startsWith("storedTransaction") }

    private fun derivations() = mockingDetails(wallet.mock).invocations
        .count { it.method.name.startsWith("addressInfosForAccount") }

    @Test
    fun `30 unpaid addresses of the new app are not handed out again`() = test {
        restore(AddressType.P2WPKH to 29u)
        assertFailsWith<OnchainWalletScanOwed> { sut.newAddress() }
        syncAndScan()

        assertEquals(30u, sut.newAddress().index)
        assertEquals(emptyMap(), record().backupIndexes)
    }

    @Test
    fun `an index above the one of ldk-node counts and one below it changes nothing`() = test {
        nodeIndex = 10u
        restore(AddressType.P2WPKH to 40u)
        sut.sync()
        assertEquals(41u, sut.newAddress().index)

        restore(AddressType.P2WPKH to 5u)
        sut.sync()
        assertEquals(11u, sut.newAddress().index)
    }

    @Test
    fun `an index reserved for a contact above the one of the backup still wins`() = test {
        reserved = mapOf(AddressType.P2WPKH to 50u)
        restore(AddressType.P2WPKH to 40u)
        syncAndScan()

        assertEquals(51u, sut.newAddress().index)
        assertEquals(emptyMap(), record().backupIndexes)
    }

    @Test
    fun `an index 1000 above the one of ldk-node is taken and one further waits for the scan`() = test {
        nodeIndex = 10u
        restore(AddressType.P2WPKH to 1_010u)
        assertNull(floor())
        sut.sync()
        assertEquals(1_010u, floor())
        assertEquals(1_010u, wallet.revealed[SEGWIT])

        restore(AddressType.P2WPKH to 1_011u)
        sut.sync()
        assertEquals(10u, floor())
        assertEquals(1_011u, record().receiveIndexes()[AddressType.P2WPKH])
        assertFalse(sut.facts().handsOutBeforeScan)
        assertFailsWith<OnchainWalletScanOwed> { sut.newAddress() }

        assertTrue(sut.runOwedScan())
        assertEquals(emptyMap(), record().backupIndexes)
        assertEquals(11u, sut.newAddress().index)
    }

    @Test
    fun `after the scan an index 650 above a paid address is taken and hands out nothing before a sync`() = test {
        restore(AddressType.P2WPKH to 2_650u)
        wallet.paid = 2_000u
        syncAndScan()

        assertEquals(2_650u, floor())
        assertEquals(2_650u, wallet.revealed[SEGWIT])
        assertFailsWith<OnchainWalletScanOwed> { sut.newAddress() }
        sut.sync()
        assertEquals(2_651u, sut.newAddress().index)
    }

    @Test
    fun `after the scan an index 1000 above the paid ones is taken and one further is dropped for good`() = test {
        restore(AddressType.P2WPKH to 3_000u)
        wallet.paid = 2_000u
        syncAndScan()
        assertEquals(3_000u, floor())

        restore(AddressType.P2WPKH to 3_001u)
        wallet.paid = 2_000u
        syncAndScan()
        assertNull(record().receiveIndexes()[AddressType.P2WPKH])
        assertEquals(2_001u, sut.newAddress().index)

        restore(AddressType.P2WPKH to Int.MAX_VALUE.toUInt())
        syncAndScan()
        assertEquals(emptyMap(), record().backupIndexes)
    }

    @Test
    fun `nothing is decided while a listed payment has no details`() = test {
        listOf(2_650u to 2_650u, 3_001u to null).forEach { (index, floor) ->
            hasDetails = false
            restore(AddressType.P2WPKH to index)
            wallet.paid = 2_000u
            syncAndScan()
            assertTrue(sut.facts().syncOwed)
            sut.sync()
            // The next sync is an ordinary one
            assertFalse(sut.facts().syncOwed)
            assertEquals(OnchainAddressWait.LOADING, addressWait())
            assertEquals(mapOf(SEGWIT.floorKey() to index), record().backupIndexes)
            assertFailsWith<OnchainWalletScanOwed> { sut.newAddress() }

            hasDetails = true
            sut.sync()
            assertEquals(emptyMap(), record().backupIndexes)
            assertEquals(floor, floor())
        }
    }

    @Test
    fun `an index whose payments never get details is dropped at the third sync after the scan`() = test {
        hasDetails = false
        restore(AddressType.P2WPKH to 2_650u)
        wallet.paid = 2_000u
        syncAndScan()
        repeat(2) {
            sut.sync()
            assertFailsWith<OnchainWalletScanOwed> { sut.newAddress() }
        }

        sut.stop()
        sut = service()
        sut.open(0)
        assertFailsWith<OnchainWalletScanOwed> { sut.newAddress() }
        sut.sync()

        assertEquals(2_001u, sut.newAddress().index)
        assertEquals(emptyMap(), record().backupIndexes)
        assertEquals(emptyMap(), record().backupIndexSyncs)
        assertEquals(OnchainAddressWait.NONE, addressWait())
    }

    @Test
    fun `a type that is off is looked at once for its index and stays off`() = test {
        restore(AddressType.P2TR to 3u)
        assertEquals(3u, floor(TAPROOT))
        assertNull(wallet.revealed[TAPROOT])
        syncAndScan()
        assertEquals(3u, wallet.asked[TAPROOT])
        assertEquals(listOf(AddressType.P2WPKH), sut.monitoredAddressTypes())

        restore(AddressType.P2TR to 1_500u)
        syncAndScan()
        assertTrue(TAPROOT.floorKey() in record().scanned)
        assertEquals(emptyMap(), record().backupIndexes)
        assertNull(floor(TAPROOT))
        assertEquals(listOf(AddressType.P2WPKH), sut.monitoredAddressTypes())
    }

    @Test
    fun `the record keeps the highest paid receive index and no shown or change one`() = test {
        restore(AddressType.P2WPKH to 9u)
        wallet.paid = 8u
        syncAndScan()
        syncAndLook()
        assertEquals(9u, floor())
        assertEquals(mapOf(AddressType.P2WPKH to 8u), record().paidReceiveIndexes())

        verifyBlocking(wallet.mock, never()) {
            addressInfosForAccount(any(), any(), eq(OnchainKeychainKind.INTERNAL), any(), any())
        }
    }

    @Test
    fun `the paid index stays when its coin is spent, also for a wallet that finds both at once`() = test {
        restore()
        wallet.paid = 8u
        syncAndScan()
        syncAndLook()
        wallet.payments["spent-8"] = 0u
        syncAndLook()
        assertEquals(mapOf(AddressType.P2WPKH to 8u), record().paidReceiveIndexes())

        restore()
        wallet.paid = 8u
        wallet.payments["spent-8"] = 0u
        assertEquals(emptyMap(), record().paidReceiveIndexes())
        syncAndScan()
        syncAndLook()
        assertEquals(mapOf(AddressType.P2WPKH to 8u), record().paidReceiveIndexes())
    }

    @Test
    fun `a paid index is found past unpaid ones, and once the payment has details`() = test {
        hasDetails = false
        restore()
        wallet.paid = 999u
        syncAndScan()
        syncAndLook()
        assertEquals(emptyMap(), record().paidReceiveIndexes())

        hasDetails = true
        syncAndLook()
        assertEquals(mapOf(AddressType.P2WPKH to 999u), record().paidReceiveIndexes())

        // Above the floor, and then above the payment before it
        wallet.syncGap = 1_000u
        wallet.paid = 1_500u
        syncAndLook()
        assertEquals(mapOf(AddressType.P2WPKH to 1_500u), record().paidReceiveIndexes())
    }

    @Test
    fun `a paid index far above unpaid ones is found below the floor`() = test {
        restore(AddressType.P2WPKH to 2_650u)
        wallet.paid = 2_000u
        syncAndScan()
        syncAndLook()
        assertEquals(2_650u, floor())
        // The raise comes with the scan, and the look after it has the floor
        assertEquals(mapOf(AddressType.P2WPKH to 2_000u), record().paidReceiveIndexes())
    }

    @Test
    fun `the look reads and derives nothing while nothing is new, also after an app start`() = test {
        restore()
        wallet.paid = 8u
        syncAndScan()
        sut.sync()
        assertEquals(emptyMap(), record().paidReceiveIndexes())
        sut.recordPaidIndexes()
        assertEquals(mapOf(AddressType.P2WPKH to 8u), record().paidReceiveIndexes())

        sut.stop()
        sut = service()
        sut.open(0)
        sut.sync()
        val before = detailReads() to derivations()
        assertTrue(before.first > 0 && before.second > 0)
        sut.recordPaidIndexes()
        assertEquals(before, detailReads() to derivations())

        wallet.syncGap = 25u
        wallet.paid = 9u
        syncAndLook()
        assertEquals(mapOf(AddressType.P2WPKH to 9u), record().paidReceiveIndexes())
    }

    @Test
    fun `the backup gets the highest index handed out and no account above 0`() {
        val floors = OnchainWalletFloors(restored = true)
            .raise(SEGWIT, 4u)
            .raise(OnchainAccount(AddressType.P2WPKH, 1u), 999u)
            .withBackupIndexes(mapOf(AddressType.P2WPKH to 2_000u, AddressType.P2TR to 0u))

        assertEquals(mapOf(AddressType.P2WPKH to 2_000u, AddressType.P2TR to 0u), floors.receiveIndexes())
        assertEquals(
            mapOf("nativeSegwit" to JsonPrimitive(4)),
            floors.withoutBackupIndex(SEGWIT).withoutBackupIndex(TAPROOT).receiveIndexes().toBackupField()?.toMap(),
        )
        assertNull(OnchainWalletFloors().receiveIndexes().toBackupField())
    }

    @Test
    fun `only the record a restore starts with takes the indexes of a backup`() {
        val indexes = mapOf(AddressType.P2WPKH to 29u)
        val wiped = OnchainWalletFloors(restored = true)
        assertEquals(mapOf(SEGWIT.floorKey() to 29u), wiped.withBackupIndexes(indexes).backupIndexes)

        listOf(OnchainWalletFloors(), wiped.copy(isStoreCreated = true), wiped.copy(walletTag = "tag")).forEach {
            assertEquals(it, it.withBackupIndexes(indexes))
        }
    }

    @Test
    fun `both apps read the same backup and an entry that cannot be read is left out alone`() {
        assertEquals(
            mapOf(AddressType.P2WPKH to 40u, AddressType.P2TR to 0u),
            receiveIndexesOfBackup(fixture("wallet-receive-indexes").onchainReceiveIndexes),
        )
        listOf("wallet-receive-indexes-missing", "wallet-receive-indexes-undecodable").forEach {
            assertEquals(emptyMap(), receiveIndexesOfBackup(fixture(it).onchainReceiveIndexes))
        }
        val edges = """{"nativeSegwit": 2147483647, "taproot": 2147483648, "legacy": "3", "nestedSegwit": null}"""
        assertEquals(
            mapOf(AddressType.P2WPKH to Int.MAX_VALUE.toUInt()),
            receiveIndexesOfBackup(json.parseToJsonElement(edges)),
        )
    }

    @Test
    fun `a model without the field, as released versions have it, reads the backup`() {
        val old = json.decodeFromString<ReleasedWalletBackup>(text("wallet-receive-indexes"))

        val reserved = old.privatePaykitHighestReservedReceiveIndexByAddressType
        assertEquals(mapOf("nativeSegwit" to 12, "taproot" to 3), reserved)
        assertEquals(1_798_740_000_000, old.createdAt)
    }

    private fun fixture(name: String) = json.decodeFromString<WalletBackupV1>(text(name))

    private fun text(name: String) = requireNotNull(javaClass.getResourceAsStream("/$name.json")).reader().readText()

    @Serializable
    private data class ReleasedWalletBackup(
        val version: Int = 1,
        val createdAt: Long,
        val transfers: List<TransferEntity>,
        val privatePaykitHighestReservedReceiveIndexByAddressType: Map<String, Int>? = null,
    )
}
