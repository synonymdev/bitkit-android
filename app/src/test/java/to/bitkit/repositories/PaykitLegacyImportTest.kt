package to.bitkit.repositories

import com.synonym.bitkitcore.LegacyPaykitBackup
import com.synonym.bitkitcore.LegacyPaykitBackupException
import com.synonym.bitkitcore.LegacyPaykitContact
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.encodeToJsonElement
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.mockito.Mockito.mockingDetails
import org.mockito.kotlin.any
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.mock
import org.mockito.kotlin.verifyBlocking
import org.mockito.kotlin.whenever
import to.bitkit.data.backup.PaykitWalletBackupStore
import to.bitkit.data.keychain.Keychain
import to.bitkit.di.json
import to.bitkit.ext.toHex
import to.bitkit.models.PaykitLegacyBackup
import to.bitkit.models.PaykitPaymentStateBackup
import to.bitkit.models.PaykitWalletBackup
import to.bitkit.models.PubkyPublicKeyFormat
import to.bitkit.services.paykit.LegacyPaykitReader
import to.bitkit.services.paykit.PaykitJsonFile
import to.bitkit.services.paykit.PaykitPeers
import to.bitkit.services.paykit.PaykitUsdtContacts
import to.bitkit.services.paykit.PaykitWalletService
import to.bitkit.test.BaseUnitTest
import to.bitkit.test.memoryKeychain
import to.bitkit.utils.AppError
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The two states of 3.2 are what bitkit-core reads from its fixtures `uploaded.hex` and `current.hex`. */
@OptIn(ExperimentalCoroutinesApi::class)
class PaykitLegacyImportTest : BaseUnitTest() {
    private companion object {
        const val ACCOUNT = "pubkytkrq8zmwb8a3m9k15csu3q17qmfgqnp9dskbrg9uq1rydpyxp7qy"
        const val SAVED = "pubkyorhzqdiexwmi6iidktucgud63ufa5nwtsuzdxe176a8izd6jsqky"
        const val REMOVED = "pubky7ir1ttte48bcp4zjychjyscicrwi1j34mtt91ptsafdbjmr8g9eo"
        const val BLOCKED = "pubkyp37b3zjjsn5a9wj46uniud9x6uz1ifaspa6kphzr9x6c5ynomxao"
        const val SECRET_KEY = "secret"
        val GENERATION_KEY = "${Keychain.Key.PAYKIT_KEY_GENERATION.name}:$ACCOUNT"

        /** What the last wallet backup held, before one contact was deleted and the other one renamed. */
        val UPLOADED = state(listOf(contact(REMOVED, "Robin"), contact(SAVED, "Alex")), BLOCKED)
        val CURRENT = state(listOf(contact(SAVED, "Alex work", "Alex public")), REMOVED, BLOCKED)

        fun contact(key: String, label: String?, displayName: String? = null) =
            LegacyPaykitContact(key.removePrefix("pubky"), label, displayName)

        fun state(contacts: List<LegacyPaykitContact>, vararg blocked: String) =
            LegacyPaykitBackup(contacts, blocked.map { it.removePrefix("pubky") }, emptyList(), emptyList())
    }

    @get:Rule
    val folder = TemporaryFolder()

    private val keychain = memoryKeychain()
    private val walletBackup = PaykitWalletBackupStore(keychain, json)
    private val backupRepo = mock<BackupRepo>()
    private val openToken = MutableStateFlow(1L)
    private val isOnline = MutableStateFlow(ConnectivityState.CONNECTED)
    private val connectivityRepo = mock<ConnectivityRepo>()
    private val wallet = mock<PaykitWalletService>()
    private val reader = Reader()
    private val list = ContactList()
    private lateinit var usdtContacts: PaykitUsdtContacts
    private lateinit var sut: PaykitLegacyImport

    private class Reader : LegacyPaykitReader {
        var server: suspend () -> LegacyPaykitBackup? = { null }
        var export: () -> LegacyPaykitBackup = { throw LegacyPaykitBackupException.InvalidBackup() }
        val fetches = mutableListOf<Triple<String, String, ULong>>()

        override suspend fun fetchLegacyPaykitState(
            expectedPublicKey: String,
            secretKeyHex: String,
            minimumGeneration: ULong,
        ): LegacyPaykitBackup? {
            fetches += Triple(expectedPublicKey, secretKeyHex, minimumGeneration)
            return server()
        }

        override fun readLegacyPaykitBackup(sdkStateHex: String, expectedPublicKey: String): LegacyPaykitBackup {
            assertEquals("00ff" to ACCOUNT, sdkStateHex to expectedPublicKey)
            return export()
        }
    }

    private inner class ContactList : PaykitLegacyImport.ContactList {
        var contacts = setOf<String>()
        var blocked = setOf<String>()
        var deleted = setOf<String>()
        var secretKey: String? = SECRET_KEY
        var beforeChange: suspend (String) -> Unit = {}
        var onDeletedRead: () -> Unit = {}
        var isCurrent = true

        /** Everything done to the list, in order, with the names saved by then. */
        val changes = mutableListOf<String>()

        override val publicKey = ACCOUNT
        override suspend fun secretKey() = secretKey
        override fun requireCurrent() = check(isCurrent) { "Signed out" }
        override suspend fun deleted() = deleted.also { onDeletedRead() }

        override suspend fun block(publicKeys: List<String>, takenOver: () -> Set<String>) =
            peers().missingBlocks(publicKeys, takenOver()).forEach {
                change("block", it)
                blocked = blocked + it
            }

        override suspend fun add(publicKeys: List<String>) =
            (publicKeys - contacts - blocked - deleted).forEach {
                change("add", it)
                contacts = contacts + it
            }

        override suspend fun reload() {
            changes += "reload"
        }

        fun peers() = PaykitPeers(contacts - blocked, blocked)

        private suspend fun change(name: String, key: String) {
            beforeChange(key)
            changes += "$name $key ${names()}"
        }
    }

    @Before
    fun setUp() {
        whenever(connectivityRepo.isOnline).thenReturn(isOnline)
        whenever(wallet.openToken).thenReturn(openToken)
        whenever { wallet.peers() }.thenAnswer { list.peers() }
        keep(export = false)
        val serializer = MapSerializer(String.serializer(), String.serializer())
        usdtContacts = PaykitUsdtContacts(PaykitJsonFile(folder.root.resolve("usdt.json"), serializer) { emptyMap() })
        sut = createSut()
    }

    private fun createSut() = PaykitLegacyImport(
        reader = reader,
        wallet = wallet,
        walletBackup = walletBackup,
        usdtContacts = usdtContacts,
        backupRepo = { backupRepo },
        connectivityRepo = connectivityRepo,
        keychain = keychain,
        json = json,
    )

    private fun keep(export: Boolean, usdt: String? = null) {
        val sdkState = """{"sdkState":"00ff","consumedPrivatePaymentListVersions":{}}""".takeIf { export }
        val payments = usdt?.let { PaykitPaymentStateBackup(usdt = Json.parseToJsonElement(it)) }
        whenever { backupRepo.keepPaykitLegacyBackup() }
            .thenReturn(Result.success(PaykitLegacyBackup(sdkState, payments)))
    }

    private fun names() = sut.names(ACCOUNT)

    private fun isDone() = walletBackup.load().isLegacyImportDone(PubkyPublicKeyFormat.toBytes(ACCOUNT)!!)

    private fun unavailable(): Nothing = throw LegacyPaykitBackupException.StateUnavailable()

    @Test
    fun `an upgraded phone gets the blocks first, then the names, then the contacts, and never runs again`() = test {
        keychain.upsertString(GENERATION_KEY, "3")
        keep(export = true)
        reader.server = { CURRENT }

        assertTrue(sut.run(list))

        val names = mapOf(SAVED to "Alex work")
        assertEquals(
            listOf(
                "block $REMOVED ${emptyMap<String, String>()}",
                "block $BLOCKED ${emptyMap<String, String>()}",
                "reload",
                "add $SAVED $names",
                "reload",
            ),
            list.changes,
        )
        assertEquals(listOf(Triple(ACCOUNT, SECRET_KEY, 3uL)), reader.fetches)
        val identity = PubkyPublicKeyFormat.toBytes(ACCOUNT)!!.toHex()
        assertEquals<JsonElement>(
            Json.parseToJsonElement(
                """{"legacyImport":{"$identity":{"names":{"$SAVED":"Alex work"},"done":true}}}"""
            ),
            Json.encodeToJsonElement(walletBackup.load()),
        )
        assertTrue(sut.areBlocksIn())
        // Nothing was paid, sent, accepted or withdrawn: the wallet itself was only asked who is on its list.
        assertEquals(setOf("getOpenToken", "peers"), mockingDetails(wallet).invocations.map { it.method.name }.toSet())

        openToken.value = 2
        assertFalse(sut.areBlocksIn())
        assertTrue(sut.run(list))
        assertTrue(sut.areBlocksIn())
        assertEquals(1, reader.fetches.size)
    }

    @Test
    fun `an import cut short carries on with who is missing`() = test {
        val other = PubkyPublicKeyFormat.fromBytes(ByteArray(32) { 7 })!!
        reader.server = { state(CURRENT.contacts + contact(other, null), REMOVED) }
        list.beforeChange = { if (it == other) throw AppError("cut short") }

        assertFailsWith<AppError> { sut.run(list) }

        assertEquals(setOf(SAVED), list.contacts)
        assertFalse(isDone())
        assertTrue(sut.areBlocksIn())

        list.beforeChange = {}
        list.changes.clear()
        sut = createSut()
        assertTrue(sut.run(list))

        assertEquals(listOf("add $other ${names()}"), list.changes.filter { it != "reload" })
        assertEquals(mapOf(SAVED to "Alex work", other to ""), names())
        assertTrue(isDone())
    }

    @Test
    fun `no contact is saved while a block can't be`() = test {
        reader.server = { CURRENT }
        list.beforeChange = { if (it == BLOCKED) throw AppError("refused") }

        assertFailsWith<AppError> { sut.run(list) }

        assertEquals(emptySet(), list.contacts)
        assertEquals(emptyMap(), names())
        assertFalse(sut.areBlocksIn())
        assertFalse(isDone())
    }

    @Test
    fun `an import whose wallet closed meanwhile saves nothing more, whatever wallet is open now`() = test {
        keep(
            export = false,
            usdt = """{"attempts":[{"identity":"$ACCOUNT","quoteId":"quote","contact":"$SAVED"}]}""",
        )
        // Signed out or wiped, and maybe signed in again: before the state is there, and once the blocks are in.
        listOf(0L, 2L).forEach { now ->
            openToken.value = 1
            reader.server = {
                openToken.value = now
                state(emptyList())
            }
            assertFails { sut.run(list) }

            openToken.value = 1
            reader.server = { CURRENT }
            list.blocked = emptySet()
            list.beforeChange = { if (it == BLOCKED) openToken.value = now }
            assertFails { sut.run(list) }

            assertTrue(walletBackup.load().isEmpty)
            assertEquals(emptyMap(), usdtContacts.backup())
            assertEquals(emptySet(), list.contacts)
        }
    }

    @Test
    fun `a wipe waits for what an import is saving`() = test {
        reader.server = { CURRENT }
        val (started, finish) = CompletableDeferred<Unit>() to CompletableDeferred<Unit>()
        whenever { keychain.upsertString(any(), any()) }.doSuspendableAnswer {
            started.complete(Unit)
            finish.await()
        }
        val import = async { runCatching { sut.run(list) } }
        started.await()

        openToken.value = 0
        val wipe = launch { sut.resetForWipe() }
        runCurrent()
        assertFalse(wipe.isCompleted)

        finish.complete(Unit)
        wipe.join()
        assertTrue(import.await().isFailure)
        verifyBlocking(keychain) { upsertString(any(), any()) }
    }

    @Test
    fun `offline nothing is read or changed until the network is back`() = test {
        keep(export = true)
        reader.export = { UPLOADED }
        isOnline.value = ConnectivityState.DISCONNECTED

        assertFalse(sut.run(list))
        assertEquals(0, reader.fetches.size)

        isOnline.value = ConnectivityState.CONNECTED
        reader.server = {
            isOnline.value = ConnectivityState.DISCONNECTED
            unavailable()
        }
        assertFailsWith<LegacyPaykitBackupException> { sut.run(list) }
        assertEquals(emptyList(), list.changes)

        isOnline.value = ConnectivityState.CONNECTED
        reader.server = { CURRENT }
        assertTrue(sut.run(list))
        assertTrue(isDone())
    }

    @Test
    fun `an unreachable homeserver lets the backup's contacts in, blocks nobody and is asked again`() = test {
        keep(export = true)
        reader.export = { UPLOADED }
        reader.server = { unavailable() }

        assertFalse(sut.run(list))

        assertEquals(setOf(SAVED, REMOVED), list.contacts)
        assertEquals(emptySet(), list.blocked, "The user can have added the blocked one back on 3.2 since")
        assertFalse(isDone())
        assertFalse(sut.areBlocksIn(), "Whom the user deleted since isn't known")

        reader.server = { CURRENT }
        assertTrue(sut.run(list))

        assertEquals(setOf(REMOVED, BLOCKED), list.blocked)
        assertEquals(mapOf(SAVED to "Alex"), names())
        assertTrue(sut.areBlocksIn())
        assertTrue(isDone())
    }

    @Test
    fun `a contact added back on 3_2 after the backup's copy was made comes over`() = test {
        keep(export = true)
        reader.export = { UPLOADED }
        reader.server = { unavailable() }
        sut.run(list)

        reader.server = { state(CURRENT.contacts + contact(BLOCKED, "Back")) }
        assertTrue(sut.run(list))

        assertEquals(setOf(SAVED, REMOVED, BLOCKED), list.contacts)
        assertEquals(emptySet(), list.blocked)
        assertTrue(isDone())
    }

    @Test
    fun `a homeserver state no later try reads leaves the backup's copy until the wallet opens again`() = test {
        keep(export = true)
        reader.export = { UPLOADED }
        val errors = listOf(
            LegacyPaykitBackupException.InvalidBackup(),
            LegacyPaykitBackupException.IdentityMismatch(),
            LegacyPaykitBackupException.UnsupportedVersion(),
        )
        errors.forEachIndexed { index, error ->
            openToken.value = index + 1L
            reader.server = { throw error }

            repeat(2) { assertTrue(sut.run(list)) }

            assertEquals(index + 1, reader.fetches.size)
            assertEquals(setOf(SAVED, REMOVED), list.contacts)
            assertEquals(setOf(BLOCKED), list.blocked)
            assertTrue(sut.areBlocksIn())
            assertFalse(isDone())
        }
    }

    @Test
    fun `whom the user adds back is no contact of 3_2 any more, also while an import runs`() = test {
        keep(export = true)
        reader.export = { UPLOADED }
        reader.server = { unavailable() }
        sut.run(list)
        assertEquals(setOf(SAVED, REMOVED), names().keys)

        reader.server = {
            // The user deleted Robin and adds Robin back while the homeserver answers.
            sut.forget(ACCOUNT, setOf(REMOVED))
            CURRENT
        }
        assertTrue(sut.run(list))

        assertEquals(setOf(SAVED, REMOVED), list.contacts)
        assertEquals(setOf(BLOCKED), list.blocked)
        assertEquals(setOf(SAVED), names().keys)
        assertTrue(isDone())
    }

    @Test
    fun `whom the user adds while an import is about to save them isn't counted as taken over`() = test {
        reader.server = { CURRENT }
        list.beforeChange = { if (it == BLOCKED) sut.forget(ACCOUNT, setOf(SAVED)) }

        assertTrue(sut.run(list))

        assertEquals(emptyMap(), names())
    }

    @Test
    fun `whom the user adds as a wipe closes the wallet is kept nowhere`() = test {
        reader.server = { CURRENT }
        sut.run(list)
        openToken.value = 0
        sut.resetForWipe()

        sut.forget(ACCOUNT, setOf(SAVED))

        assertEquals(setOf(SAVED), names().keys)
        // The same identity's wallet, restored without what this one had kept.
        walletBackup.update { PaykitWalletBackup() }
        list.contacts = emptySet()
        openToken.value = 2
        assertTrue(sut.run(list))
        assertEquals(setOf(SAVED), names().keys)
    }

    @Test
    fun `an import of an identity that signed out doesn't count for the wallet of the next one`() = test {
        sut.run(list)
        assertTrue(isDone())
        openToken.value = 2
        list.isCurrent = false

        assertFails { sut.run(list) }

        assertFalse(sut.areBlocksIn(), "Whom the next identity deleted on 3.2 isn't known")
        list.isCurrent = true
        walletBackup.update { PaykitWalletBackup() }
        reader.server = { CURRENT }
        assertTrue(sut.run(list))
        assertEquals(setOf(REMOVED, BLOCKED), list.blocked)
    }

    @Test
    fun `the Shop import waits until the names are saved, not only the blocks`() = test {
        reader.server = { CURRENT }
        list.onDeletedRead = { throw AppError("offline") }

        assertFailsWith<AppError> { sut.run(list) }

        assertEquals(setOf(REMOVED, BLOCKED), list.blocked)
        assertFalse(sut.areBlocksIn(), "A seller added now would lose the name from 3.2")

        list.onDeletedRead = {}
        assertTrue(sut.run(list))
        assertTrue(sut.areBlocksIn())
        assertEquals(mapOf(SAVED to "Alex work"), names())
    }

    @Test
    fun `an import that left someone out, as the user deleted them meanwhile, is tried again`() = test {
        reader.server = { CURRENT }
        list.onDeletedRead = { list.deleted = setOf(SAVED) }

        assertFalse(sut.run(list))
        assertFalse(isDone())

        assertTrue(sut.run(list))
        assertEquals(emptySet(), list.contacts)
        assertTrue(isDone())
    }

    @Test
    fun `the user is neither blocked nor a contact`() = test {
        reader.server = { state(CURRENT.contacts + contact(ACCOUNT, "Me"), ACCOUNT, BLOCKED) }

        assertTrue(sut.run(list))

        assertEquals(setOf(SAVED), list.contacts)
        assertEquals(setOf(BLOCKED), list.blocked)
        assertEquals(setOf(SAVED), names().keys)
        assertTrue(isDone())
    }

    @Test
    fun `with neither source readable nothing changes and the Shop import keeps waiting`() = test {
        keep(export = true)
        reader.server = { throw LegacyPaykitBackupException.InvalidBackup() }

        assertFailsWith<LegacyPaykitBackupException> { sut.run(list) }
        assertFailsWith<LegacyPaykitBackupException> { sut.run(list) }

        assertEquals(2, reader.fetches.size)
        assertEquals(emptyList(), list.changes)
        assertFalse(sut.areBlocksIn())
        assertTrue(walletBackup.load().isEmpty)

        keep(export = false)
        assertFailsWith<LegacyPaykitBackupException> { sut.run(list) }
        assertFalse(sut.areBlocksIn())
    }

    @Test
    fun `an identity without any old data is done at once`() = test {
        assertTrue(sut.run(list))

        assertEquals(listOf(Triple(ACCOUNT, SECRET_KEY, 1uL)), reader.fetches)
        assertEquals(emptyList(), list.changes)
        assertEquals(emptyMap(), names())
        assertTrue(isDone())
    }

    @Test
    fun `another identity's export counts as none`() = test {
        keep(export = true)
        reader.export = { throw LegacyPaykitBackupException.IdentityMismatch() }

        assertTrue(sut.run(list))

        assertEquals(emptyList(), list.changes)
        assertTrue(isDone())
    }

    @Test
    fun `an empty homeserver isn't believed when the phone or the backup knows of old data`() = test {
        keychain.upsertString(GENERATION_KEY, "1")
        assertTrue(sut.run(list))
        assertTrue(sut.areBlocksIn())
        assertFalse(isDone())

        openToken.value = 2
        keep(export = true)
        reader.export = { UPLOADED }
        assertTrue(sut.run(list))
        assertEquals(setOf(SAVED, REMOVED), list.contacts)
        assertFalse(isDone())
    }

    @Test
    fun `whom the user added, deleted or blocked since stays so`() = test {
        val blocked = PubkyPublicKeyFormat.fromBytes(ByteArray(32) { 7 })!!
        val added = PubkyPublicKeyFormat.fromBytes(ByteArray(32) { 8 })!!
        reader.server = {
            state(CURRENT.contacts + contact(blocked, "Bob") + contact(added, "Carol"), REMOVED, BLOCKED)
        }
        list.contacts = setOf(REMOVED, added)
        list.blocked = setOf(blocked)
        list.deleted = setOf(SAVED)

        assertTrue(sut.run(list))

        assertEquals(setOf(REMOVED, added), list.contacts)
        assertEquals(setOf(blocked, BLOCKED), list.blocked)
        assertEquals(emptyMap(), names())
        assertTrue(isDone())
    }

    @Test
    fun `a contact taken over without a name gets the one the homeserver has`() = test {
        keep(export = true)
        reader.export = { state(listOf(contact(SAVED, " ", null))) }
        reader.server = { unavailable() }
        sut.run(list)
        assertEquals(mapOf(SAVED to ""), names())

        openToken.value = 2
        reader.server = { state(listOf(contact(SAVED, "", "Alex public "))) }
        sut.run(list)

        assertEquals(mapOf(SAVED to "Alex public "), names())
    }

    @Test
    fun `an identity whose key Ring doesn't share takes the backup's contacts and is done`() = test {
        list.secretKey = null
        keep(export = true)
        reader.export = { UPLOADED }

        assertTrue(sut.run(list))

        assertEquals(emptyList(), reader.fetches)
        assertEquals(setOf(SAVED, REMOVED), list.contacts)
        assertTrue(isDone())
    }

    @Test
    fun `a Paykit part that can't be decoded is left alone while the contacts come in`() = test {
        keychain.upsertString(Keychain.Key.PAYKIT_WALLET_BACKUP.name, "damaged")
        reader.server = { CURRENT }

        assertTrue(sut.run(list))

        assertEquals(setOf(SAVED), list.contacts)
        assertEquals(setOf(REMOVED, BLOCKED), list.blocked)
        assertEquals("damaged", keychain.loadString(Keychain.Key.PAYKIT_WALLET_BACKUP.name))
    }

    @Test
    fun `without the stored wallet backup only the homeserver's state counts and it isn't done`() = test {
        whenever { backupRepo.keepPaykitLegacyBackup() }.thenReturn(Result.failure(AppError("offline")))
        assertFailsWith<AppError> { sut.run(list) }
        assertFalse(sut.areBlocksIn())

        reader.server = { CURRENT }
        assertFalse(sut.run(list), "The backup is asked for again")

        assertEquals(setOf(SAVED), list.contacts)
        assertTrue(sut.areBlocksIn())
        assertFalse(isDone())

        keep(export = false)
        assertTrue(sut.run(list))
        assertTrue(isDone())
    }

    @Test
    fun `the user waits for ten people at most and sees them after each ten`() = test {
        val keys = (1..25).map { PubkyPublicKeyFormat.fromBytes(ByteArray(32) { _ -> it.toByte() })!! }
        reader.server = { state(keys.map { contact(it, null) }) }

        assertTrue(sut.run(list))

        assertEquals(keys.toSet(), list.contacts)
        assertEquals(listOf(0, 11, 22, 28), list.changes.indices.filter { list.changes[it] == "reload" })
    }

    @Test
    fun `whom USDT transfers went to and came from is known again, for this identity alone`() = test {
        val contact = SAVED.removePrefix("pubky")
        keep(
            export = false,
            usdt = """{"attempts":[
                {"identity":"$ACCOUNT","quoteId":"Quote","contact":"$contact","wallet":"w","paymentStarted":true},
                {"identity":"$ACCOUNT","quoteId":"here","contact":"$contact"},
                {"identity":"$BLOCKED","quoteId":"other","contact":"$contact"}
            ],"receipts":[
                {"identity":"$ACCOUNT","transferId":"0xAB:1","requestId":{"counterparty":"$REMOVED"}}
            ]}""",
        )
        usdtContacts.set("here", BLOCKED)

        assertTrue(sut.run(list))

        assertEquals(mapOf("here" to BLOCKED, "Quote" to SAVED, "0xab:1" to REMOVED), usdtContacts.backup())
    }

    @Test
    fun `USDT payments that can't be decoded don't hold the import up`() = test {
        keep(export = false, usdt = """{"attempts":[{"quoteId":1}]}""")
        reader.server = { CURRENT }

        assertTrue(sut.run(list))

        assertEquals(emptyMap(), usdtContacts.backup())
        assertTrue(isDone())
    }
}
