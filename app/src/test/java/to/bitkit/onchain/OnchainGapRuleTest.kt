package to.bitkit.onchain

import com.synonym.bitkitcore.AddressType
import com.synonym.bitkitcore.OnchainAddressType
import com.synonym.bitkitcore.OnchainWalletException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doCallRealMethod
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.spy
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import to.bitkit.data.SettingsData
import to.bitkit.data.SettingsStore
import to.bitkit.data.WatchOnlyAccountStore
import to.bitkit.data.keychain.Keychain
import to.bitkit.test.BaseUnitTest
import to.bitkit.test.InMemoryDataStore
import to.bitkit.test.idleOnchainEventPump
import to.bitkit.usecases.SaveWalletSeedUseCase
import java.io.IOException
import java.security.MessageDigest
import kotlin.random.Random
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.ExperimentalTime

/**
 * What a wallet owes at its first open: the created mark, and every way a create, an open, a loss or a wipe can be
 * cut short and opened again. On real mark files, with a stand-in for bitkit-core.
 */
@OptIn(ExperimentalTime::class)
class OnchainGapRuleTest : BaseUnitTest() {
    private companion object {
        const val SEED = "one"
        const val STORE_PATH = "/no_backup/onchain/regtest/wallet0"
        const val SEQUENCES = 300
        const val STEPS = 14
        val NEW = Owed(null, false)
        val USED = Owed(ONCHAIN_RECOVERY_STOP_GAP, true)
        val SEGWIT = OnchainAccount(AddressType.P2WPKH)

        fun xpub(seed: String?) = "tpub-$seed"

        fun tag(seed: String?) = MessageDigest.getInstance("SHA-256").digest(xpub(seed).encodeToByteArray())
            .take(16)
            .joinToString("") { "%02x".format(it) }
    }

    private data class Owed(val gap: UInt?, val import: Boolean)

    /** Where an open ends as if the app had died there. */
    private enum class Death { AFTER_RECORD, AFTER_STORE, AFTER_MARK, AT_ADOPTION }

    @get:Rule(order = 1)
    val tempFolder = TemporaryFolder()

    private val keychain = mock<Keychain>()
    private val settingsStore = mock<SettingsStore>()
    private val watchOnlyAccountStore = mock<WatchOnlyAccountStore>()
    private val core = mock<OnchainWalletCore>()
    private val reader = mock<OnchainLdkIndexReader>()
    private val floorData = InMemoryDataStore(OnchainRevealFloorData())
    private val floorStore = spy(OnchainRevealFloorStore(floorData))
    private val mark by lazy { spy(createdMarkIn(tempFolder)) }

    private var seed: String? = null
    private var passphrase: String? = null
    private var hasStore = false
    private var death: Death? = null
    private var openError: Throwable? = null
    private lateinit var wallet: FakeWallet
    private lateinit var sut: OnchainWalletService

    @Before
    fun setUp() {
        whenever(keychain.loadString(Keychain.Key.BIP39_MNEMONIC.name)).thenAnswer { seed }
        whenever(keychain.loadString(Keychain.Key.BIP39_PASSPHRASE.name)).thenAnswer { passphrase }
        whenever(settingsStore.data).thenReturn(flowOf(SettingsData()))
        whenever { watchOnlyAccountStore.load() }.thenReturn(emptyList())
        whenever(core.storagePath(any())).thenReturn(STORE_PATH)
        whenever(core.storeExists(any())).thenAnswer { hasStore }
        whenever { core.deleteStore(any()) }.thenAnswer { hasStore = false }
        whenever { core.open(any(), anyOrNull(), any(), any(), any()) }.doSuspendableAnswer {
            openError?.let { error -> throw error }
            if (death == Death.AFTER_RECORD) error("died")
            hasStore = true
            if (death == Death.AFTER_STORE) error("died")
            wallet = FakeWallet.create(listOf(OnchainAddressType.NATIVE_SEGWIT))
            val opened = it.getArgument<String>(0)
            whenever(wallet.mock.exportOnchainWalletAccountXpub(any(), any())).thenAnswer {
                if (death == Death.AFTER_MARK) error("died")
                xpub(opened)
            }
            wallet.mock
        }
        restartApp()
    }

    /** The service of the run before is gone with everything it held in memory. */
    private fun restartApp() {
        sut = OnchainWalletService(
            ioDispatcher = testDispatcher,
            keychain = keychain,
            settingsStore = settingsStore,
            watchOnlyAccountStore = watchOnlyAccountStore,
            floorStore = floorStore,
            createdMark = mark,
            core = core,
            ldkIndexReader = reader,
            reservedIndexes = { emptyMap() },
            pump = idleOnchainEventPump(),
            clock = Clock.System,
        )
    }

    private fun create(name: String = SEED) {
        mark.write(0, name, passphrase)
        seed = name
    }

    private suspend fun open(): Owed = sut.open(0).let { Owed(it.owedScanStopGap, it.importPending) }

    /** An open that ends at [at], and a new start of the app after it. */
    private suspend fun dieInOpen(at: Death) {
        death = at
        if (at == Death.AT_ADOPTION) {
            var updates = 0
            doAnswer { if (++updates == 2) throw IOException("disk full") else it.callRealMethod() }
                .whenever(floorStore).update(any(), any())
        }
        assertFailsWith<Throwable> { sut.open(0) }
        doCallRealMethod().whenever(floorStore).update(any(), any())
        death = null
        restartApp()
    }

    private suspend fun assertOpensAsNew(message: String? = null) {
        assertEquals(NEW, open(), message)
        assertFalse(hasMark(), "the mark goes before an address can leave")
        sut.newAddress()
    }

    private suspend fun assertOpensAsUsed(message: String? = null) {
        assertEquals(USED, open(), message)
        assertFalse(hasMark(), message)
        // For good: also at the open after that
        restartApp()
        assertEquals(USED, open(), message)
    }

    private suspend fun record(): OnchainWalletFloors? = floorStore.load(0)

    private fun hasMark() = createdMarkFile(tempFolder, 0).exists()

    private suspend fun loseRecord() {
        floorData.updateData { OnchainRevealFloorData() }
    }

    private suspend fun givenRecord(floors: OnchainWalletFloors?) {
        floorData.updateData { OnchainRevealFloorData(floors?.let { mapOf("0" to it) }.orEmpty()) }
    }

    // region created mark

    @Test
    fun `a mark matches only its own seed and wallet index`() {
        mark.write(0, "one", "two")

        assertTrue(mark.matches(0, "one", "two"))
        assertFalse(mark.matches(0, "one", null))
        assertFalse(mark.matches(0, "onet", "wo"))
        assertFalse(mark.matches(0, "three", "two"))
        assertFalse(mark.matches(1, "one", "two"))
    }

    @Test
    fun `an empty passphrase counts as none in the mark`() {
        mark.write(0, "one", "")
        assertTrue(mark.matches(0, "one", null))
        mark.write(0, "one", null)
        assertTrue(mark.matches(0, "one", ""))
    }

    @Test
    fun `a mark that is missing, cut short, too long or unreadable does not match`() {
        val file = createdMarkFile(tempFolder, 0)
        assertFalse(mark.matches(0, "one", null))
        mark.write(0, "one", null)
        val whole = file.readBytes()
        assertEquals(64, whole.size)
        listOf(byteArrayOf(), whole.copyOf(63), whole + 0).forEach {
            file.writeBytes(it)
            assertFalse(mark.matches(0, "one", null), "${it.size}")
        }
        file.delete()
        file.mkdirs()
        assertFalse(mark.matches(0, "one", null))
    }

    @Test
    fun `two marks of one seed differ and hold nothing of it`() {
        val file = createdMarkFile(tempFolder, 0)
        mark.write(0, "one", null)
        val first = file.readBytes()
        mark.write(0, "one", null)
        val second = file.readBytes()

        assertNotEquals(first.take(32), second.take(32))
        assertNotEquals(first.drop(32), second.drop(32))
        assertFalse("one" in String(first, Charsets.ISO_8859_1))
    }

    @Test
    fun `deleting a mark needs none and removes what a write that died left`() {
        mark.delete(0)
        mark.write(0, "one", null)
        val copy = createdMarkFile(tempFolder, 0).resolveSibling("wallet0.tmp").apply { writeBytes(byteArrayOf(1)) }
        mark.delete(0)

        assertFalse(hasMark())
        assertFalse(copy.exists())
        mark.delete(0)
    }

    // endregion

    // region create, then the first open

    @Test
    fun `a wallet that was created opens as new`() = test {
        create()

        assertOpensAsNew()

        val expected = OnchainWalletFloors(
            isStoreCreated = true,
            walletTag = tag(SEED),
            syncedOnce = true,
            completeOnce = true,
        )
        assertEquals(expected, record()?.copy(floors = emptyMap()))
    }

    @Test
    fun `a wallet whose passphrase is empty in the keychain opens as new`() = test {
        create()
        passphrase = ""

        assertOpensAsNew()
    }

    @Test
    fun `a mark of another seed makes no wallet new`() = test {
        create()
        seed = "restored"

        assertOpensAsUsed()
    }

    @Test
    fun `a death before the mark went opens as new`() = test {
        listOf(Death.AFTER_RECORD, Death.AFTER_STORE).forEach {
            create("seed $it")
            dieInOpen(it)
            assertTrue(hasMark())

            assertOpensAsNew("$it")

            sut.wipe(0)
        }
    }

    @Test
    fun `a death between the mark and the adoption owes one scan too many`() = test {
        listOf(Death.AFTER_MARK, Death.AT_ADOPTION).forEach {
            create("seed $it")
            dieInOpen(it)
            assertFalse(hasMark())
            assertNull(record()?.walletTag)

            assertOpensAsUsed("$it")

            sut.wipe(0)
        }
    }

    @Test
    fun `a mark that cannot be deleted fails the open, stops the wallet and leaves the wallet new`() = test {
        create()
        doAnswer { throw IOException("read-only") }.whenever(mark).delete(0)

        assertFailsWith<IOException> { sut.open(0) }

        verify(wallet.mock).stop()
        assertNull(record()?.walletTag, "nothing was adopted")
        assertFailsWith<OnchainWalletNotOpen> { sut.newAddress() }

        doCallRealMethod().whenever(mark).delete(0)
        restartApp()
        assertOpensAsNew()
    }

    @Test
    fun `an open that failed in the store keeps the mark`() = test {
        create()
        listOf(OnchainWalletException.Persistence("disk full"), OnchainWalletException.SeedMismatch()).forEach {
            openError = it
            assertFailsWith<Throwable> { sut.open(0) }
            assertTrue(hasMark(), "$it")
        }
        openError = null

        assertOpensAsNew()
    }

    @Test
    fun `the mark goes while the record is not adopted yet`() = test {
        create()
        var floorsAtDelete: OnchainWalletFloors? = null
        doAnswer {
            floorsAtDelete = runBlocking { record() }
            it.callRealMethod()
        }.whenever(mark).delete(0)

        open()

        assertEquals(OnchainWalletFloors(), floorsAtDelete)
    }

    // endregion

    // region losses

    @Test
    fun `an own record that owes nothing still owes nothing without a mark, and the request is discarded`() = test {
        create()
        open()
        repeat(2) {
            restartApp()
            assertEquals(NEW, open())
            assertNull(record()?.requestedGap)
        }
    }

    @Test
    fun `an own record beside a leftover mark keeps its debt and the mark goes`() = test {
        seed = SEED
        open()
        restartApp()
        create()

        assertEquals(USED, open())
        assertFalse(hasMark())
    }

    @Test
    fun `every loss of a created wallet owes the widest scan`() = test {
        val losses = mapOf<String, suspend () -> Unit>(
            "record" to { loseRecord() },
            "unreadable record" to { floorData.updateData { OnchainRevealFloorData(wasUnreadable = true) } },
            "both" to {
                hasStore = false
                loseRecord()
            },
        )
        losses.forEach { (name, lose) ->
            create("seed $name")
            assertOpensAsNew(name)
            lose()
            restartApp()

            assertOpensAsUsed(name)

            sut.wipe(0)
            loseRecord()
        }
    }

    @Test
    fun `a created wallet whose store is lost or corrupt owes the widest scan and no import`() = test {
        listOf(false, true).forEach { isCorrupt ->
            create("seed $isCorrupt")
            assertOpensAsNew()
            restartApp()
            if (isCorrupt) {
                openError = OnchainWalletException.StoreCorrupt("bad")
                whenever(core.deleteStore(any())).thenAnswer {
                    openError = null
                    hasStore = false
                }
            } else {
                hasStore = false
            }

            assertEquals(Owed(ONCHAIN_RECOVERY_STOP_GAP, false), open())

            sut.wipe(0)
        }
    }

    // endregion

    // region the real flows

    /** The seeds go through the use case the app stores them with, on the keychain and wallet of this test. */
    private val saveSeed by lazy {
        whenever(keychain.exists(Keychain.Key.BIP39_MNEMONIC.name)).thenAnswer { seed != null }
        whenever { keychain.saveString(any(), any()) }.thenAnswer {
            when (it.getArgument<String>(0)) {
                Keychain.Key.BIP39_MNEMONIC.name -> seed = it.getArgument(1)
                Keychain.Key.BIP39_PASSPHRASE.name -> passphrase = it.getArgument(1)
            }
        }
        whenever { keychain.delete(Keychain.Key.BIP39_PASSPHRASE.name) }.thenAnswer { passphrase = null }
        SaveWalletSeedUseCase(keychain, sut, mock(), testDispatcher, mock())
    }

    @Test
    fun `no wallet is noted as created before the app opens the on-chain wallet itself`() = test {
        saveSeed.saveCreated("created", "secret")
        assertFalse(hasMark())
        assertOpensAsUsed("created by a build whose wallet is ldk-node's")

        sut.wipe(0)
        seed = null
        SaveWalletSeedUseCase(keychain, sut, mock(), testDispatcher, mock()).saveExisting("restored", null)
        assertOpensAsUsed("restored")

        verify(mark, never()).write(any(), any(), anyOrNull())
    }

    @Test
    fun `no store is made while a wipe is not finished, also when that cannot be read`() = test {
        seed = SEED
        whenever(keychain.loadWipePending()).thenReturn("pending")
        assertFailsWith<OnchainWalletNotOpen> { sut.open(0) }
        whenever(keychain.loadWipePending()).thenThrow(IllegalStateException("unreadable"))
        assertFailsWith<OnchainWalletNotOpen> { sut.open(0) }

        assertFalse(hasStore)
        assertNull(record())
    }

    @Test
    fun `a wallet that is restored never opens the store and record an earlier one left`() = test {
        create()
        assertOpensAsNew()
        val old = wallet
        // Its seed is gone, as after the keychain alone was wiped, and the same words are entered again
        seed = null
        passphrase = "leftover"

        saveSeed.saveExisting(SEED, null)

        verify(old.mock).stop()
        assertFalse(hasStore)
        assertEquals(OnchainWalletFloors(restored = true), record())
        assertNull(passphrase)
        restartApp()
        assertOpensAsUsed()
    }

    @Test
    fun `a wallet that is restored where ldk-node left files does not pass for an updated one`() = test {
        whenever(reader.ldkNodeRan(0)).thenReturn(true)

        saveSeed.saveExisting(SEED, null)

        assertOpensAsUsed()
        assertEquals(false, record()?.nodeIndexCurrent)
    }

    // endregion

    // region other wallets

    @Test
    fun `a wallet ldk-node ran owes everything at every try and is known as updated in place`() = test {
        seed = SEED
        whenever(reader.ldkNodeRan(0)).thenReturn(true)
        Death.entries.forEach {
            dieInOpen(it)
            assertEquals(true, record()?.nodeIndexCurrent, "$it")
        }

        assertOpensAsUsed()

        assertEquals(true, record()?.nodeIndexCurrent)
    }

    @Test
    fun `only a first open without a mark, a store and an unreadable record is an update in place`() = test {
        whenever(reader.ldkNodeRan(0)).thenReturn(true)
        create()
        open()
        assertEquals(false, record()?.nodeIndexCurrent, "created here")

        loseRecord()
        restartApp()
        open()
        assertEquals(false, record()?.nodeIndexCurrent, "a store without its record")

        hasStore = false
        floorData.updateData { OnchainRevealFloorData(wasUnreadable = true) }
        restartApp()
        open()
        assertEquals(false, record()?.nodeIndexCurrent, "an unreadable record")

        givenRecord(OnchainWalletFloors(isStoreCreated = true, walletTag = "another", nodeIndexCurrent = true))
        restartApp()
        open()
        assertEquals(false, record()?.nodeIndexCurrent, "the record of another seed")
    }

    @Test
    fun `a lost store is no update in place any more`() = test {
        seed = SEED
        whenever(reader.ldkNodeRan(0)).thenReturn(true)
        open()
        assertEquals(true, record()?.nodeIndexCurrent)
        hasStore = false
        restartApp()

        open()

        assertEquals(false, record()?.nodeIndexCurrent)
    }

    @Test
    fun `the record of another seed decides nothing`() = test {
        val other = OnchainWalletFloors(isStoreCreated = true, walletTag = tag("other")).raise(SEGWIT, 7u)
        givenRecord(other.requireGap(20u))
        create()
        assertOpensAsNew("created here")

        sut.wipe(0)
        givenRecord(other)
        seed = "restored"
        restartApp()
        assertOpensAsUsed("restored")
        assertNull(record()?.floorOf(SEGWIT))
    }

    @Test
    fun `nothing in a record without a tag counts as scanned or imported`() = test {
        seed = SEED
        hasStore = true
        givenRecord(
            OnchainWalletFloors(
                requiredGap = ONCHAIN_RECOVERY_STOP_GAP,
                scanned = setOf(SEGWIT.floorKey()),
                importOwed = true,
                imported = setOf(SEGWIT.floorKey()),
            )
        )

        assertOpensAsUsed()
    }

    @Test
    fun `a wipe deletes the mark after the stop and before the store`() = test {
        create()
        var hadStoreAtDelete: Boolean? = null
        doAnswer {
            hadStoreAtDelete = hasStore
            it.callRealMethod()
        }.whenever(mark).delete(0)
        open()
        create()

        sut.wipe(0)

        assertEquals(true, hadStoreAtDelete)
        assertFalse(hasMark())
        verify(wallet.mock).stop()
    }

    @Test
    fun `a wipe that dies anywhere never leaves a used wallet new`() = test {
        create()
        open()
        create("mark of a create that was not finished")
        seed = SEED
        doAnswer { throw IOException("died") }.whenever(core).deleteStore(any())
        assertFailsWith<IOException> { sut.wipe(0) }
        assertFalse(hasMark())
        doAnswer { hasStore = false }.whenever(core).deleteStore(any())
        doAnswer { throw IOException("died") }.whenever(floorStore).update(eq(0), any())
        assertFailsWith<IOException> { sut.wipe(0) }
        doCallRealMethod().whenever(floorStore).update(any(), any())
        restartApp()

        assertEquals(ONCHAIN_RECOVERY_STOP_GAP, open().gap)
    }

    @Test
    fun `an open that is cancelled after its mark went leaves no wallet new that is not adopted`() = test {
        create()
        val atXpub = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val held = FakeWallet.create(listOf(OnchainAddressType.NATIVE_SEGWIT))
        whenever(held.mock.exportOnchainWalletAccountXpub(any(), any())).doSuspendableAnswer {
            atXpub.complete(Unit)
            release.await()
            xpub(SEED)
        }
        whenever(core.open(any(), anyOrNull(), any(), any(), any())).doSuspendableAnswer {
            hasStore = true
            held.mock
        }
        val opening = async { runCatching { sut.open(0) } }
        atXpub.await()
        opening.cancel()
        release.complete(Unit)
        opening.join()
        assertFalse(hasMark())
        assertNull(record()?.walletTag)
        setUp()

        assertOpensAsUsed()
    }

    // endregion

    /** The seed's life as far as the rule needs it. */
    private class Life(var isPristine: Boolean)

    @Test
    fun `a seed that handed out an address or was not created here never opens as new`() = test {
        repeat(SEQUENCES) { number ->
            val random = Random(number)
            val steps = mutableListOf<String>()
            var life: Life? = null
            var oldRecord: OnchainWalletFloors? = null
            var seeds = 0
            seed = null
            hasStore = false
            mark.delete(0)
            loseRecord()
            restartApp()
            repeat(STEPS) {
                val step = random.nextInt(12)
                steps += "$step"
                val trace = "sequence $number: $steps"
                when (step) {
                    0 -> if (seed == null) {
                        create("$number-${seeds++}")
                        life = Life(isPristine = true)
                    }

                    1 -> if (seed == null) {
                        // A create that died after its mark
                        mark.write(0, "$number-never saved", null)
                    }

                    2 -> {
                        sut.wipe(0)
                        seed = "$number-${seeds++}"
                        life = Life(isPristine = false)
                    }

                    3, 4, 5 -> if (seed != null) {
                        val before = record()
                        val isOwn = before?.walletTag == tag(seed)
                        val hadStore = hasStore
                        val owed = open()
                        if (life?.isPristine == false) {
                            if (!isOwn) assertEquals(USED, owed, trace)
                            if (!hadStore) assertEquals(ONCHAIN_RECOVERY_STOP_GAP, owed.gap, trace)
                        }
                        if (isOwn && hadStore) assertEquals(before.requiredGap, owed.gap, trace)
                        life?.isPristine = false
                        oldRecord = record()
                    }

                    6 -> if (seed != null) dieInOpen(Death.entries.random(random))
                    7 -> hasStore = false
                    8 -> loseRecord()
                    9 -> {
                        // An older state of the same phone comes back: record and seed, without the mark and the store
                        mark.delete(0)
                        hasStore = false
                        givenRecord(oldRecord)
                        life?.isPristine = false
                    }

                    10 -> {
                        doAnswer { throw IOException("died") }.whenever(floorStore).update(eq(0), any())
                        assertFailsWith<IOException> { sut.wipe(0) }
                        doCallRealMethod().whenever(floorStore).update(any(), any())
                    }

                    11 -> {
                        sut.wipe(0)
                        seed = null
                        life = null
                    }
                }
            }
            sut.stop()
        }
    }
}
