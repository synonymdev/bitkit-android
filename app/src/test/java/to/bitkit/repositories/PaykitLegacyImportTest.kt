package to.bitkit.repositories

import com.synonym.bitkitcore.Activity
import com.synonym.bitkitcore.LegacyPaykitBackup
import com.synonym.bitkitcore.LegacyPaykitBackupException
import com.synonym.bitkitcore.LegacyPaykitContact
import com.synonym.bitkitcore.LegacyPaykitPaymentAttempt
import com.synonym.bitkitcore.LegacyPaykitPaymentOutcome
import com.synonym.bitkitcore.LegacyPaykitReceipt
import com.synonym.bitkitcore.LightningActivity
import com.synonym.bitkitcore.OnchainActivity
import com.synonym.bitkitcore.PaymentState
import com.synonym.bitkitcore.PaymentType
import com.synonym.paykit.WalletException
import com.synonym.paykit.WalletFailure
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.mockito.Mockito.mockingDetails
import org.mockito.kotlin.any
import org.mockito.kotlin.description
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.mock
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyBlocking
import org.mockito.kotlin.whenever
import to.bitkit.data.backup.PaykitWalletBackupStore
import to.bitkit.data.keychain.Keychain
import to.bitkit.di.json
import to.bitkit.ext.create
import to.bitkit.ext.toHex
import to.bitkit.models.PaykitLegacyBackup
import to.bitkit.models.PaykitPaymentStateBackup
import to.bitkit.models.PaykitWalletBackup
import to.bitkit.models.PubkyPublicKeyFormat
import to.bitkit.services.paykit.LegacyPaykitPayment
import to.bitkit.services.paykit.LegacyPaykitReader
import to.bitkit.services.paykit.PaykitJsonFile
import to.bitkit.services.paykit.PaykitPeers
import to.bitkit.services.paykit.PaykitReceipt
import to.bitkit.services.paykit.PaykitReceiptStatus
import to.bitkit.services.paykit.PaykitReceipts
import to.bitkit.services.paykit.PaykitUsdtContacts
import to.bitkit.services.paykit.PaykitWalletRequests
import to.bitkit.services.paykit.PaykitWalletService
import to.bitkit.services.paykit.legacyAttempt
import to.bitkit.services.paykit.legacyReceipt
import to.bitkit.services.paykit.payments
import to.bitkit.test.BaseUnitTest
import to.bitkit.test.memoryKeychain
import to.bitkit.utils.AppError
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Instant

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
        val CURRENT = state(
            listOf(contact(SAVED, "Alex work", "Alex public")),
            REMOVED,
            BLOCKED,
            attempts = listOf(
                legacyAttempt("a1", SAVED, "r1"),
                legacyAttempt("a2", SAVED, "r2", outcome = LegacyPaykitPaymentOutcome.UNRESOLVED),
            ),
            receipts = listOf(legacyReceipt("s1", SAVED, "r1")),
        )
        const val NOW = "2026-07-20T12:00:00Z"
        val JUNE = "2026-06-01T00:00:00Z" to "2026-07-01T00:00:00Z"

        val LIGHTNING = "a1".repeat(32)
        val ONCHAIN = "b2".repeat(32)
        val UNSENT = "c3".repeat(32)
        val PAYEES = "d4".repeat(32)

        /**
         * With the IDs 3.2.1 gave its receipts for [LIGHTNING], [ONCHAIN] in a period, the USDT transfer `0xreceived:1`
         * and [UNSENT]; bitkit-ios tests with the same ones. The payee's own, for [PAYEES], came in with a payment.
         */
        val RECEIPTS = listOf(
            receipt("68665987-bbe1-495d-a885-0cb580c0bff4", "8d1c2a3b-1d2e-4f5a-8b6c-7d8e9f0a1b2c", isOwn = false),
            receipt("6f54dde8-aa4d-4f14-8f52-4bf3f0f19b67", "4f1c2a3b-1d2e-4f5a-8b6c-7d8e9f0a1b2c"),
            receipt(
                "f7d75f37-f355-477f-aac2-79438646e4bc",
                "5a1c2a3b-1d2e-4f5a-8b6c-7d8e9f0a1b2c",
                "2026-06-22T12:00:00Z" to "2026-07-22T12:00:00Z",
            ),
            receipt("b7ebc051-e71b-41ad-8fe6-9f6d8332980b", "6b1c2a3b-1d2e-4f5a-8b6c-7d8e9f0a1b2c"),
            receipt("cad1a392-2929-4eac-b6fc-e52574c4e869", "7c1c2a3b-1d2e-4f5a-8b6c-7d8e9f0a1b2c"),
        )

        private fun receipt(id: String, request: String, period: Pair<String, String>? = null, isOwn: Boolean = true) =
            legacyReceipt(id, SAVED, request, period, preparedLocally = isOwn)

        fun contact(key: String, label: String?, displayName: String? = null) =
            LegacyPaykitContact(key.removePrefix("pubky"), label, displayName)

        fun state(
            contacts: List<LegacyPaykitContact>,
            vararg blocked: String,
            attempts: List<LegacyPaykitPaymentAttempt> = emptyList(),
            receipts: List<LegacyPaykitReceipt> = emptyList(),
        ) = LegacyPaykitBackup(contacts, blocked.map { it.removePrefix("pubky") }, attempts, receipts)

        /**
         * What 3.2 saved of allowances for one contact: the IDs of those [identity] proposed, a payment of each one
         * accepted at the contact's request, and the ended ones, each named with its contact.
         */
        fun allowances(
            identity: String = ACCOUNT,
            ids: List<String> = emptyList(),
            paid: List<String> = emptyList(),
            ended: List<String> = emptyList(),
        ): String {
            val spends = paid.joinToString {
                """{"counterparty":"$SAVED","allowanceId":"$it","amountSats":1500,"admittedAt":"$NOW"}"""
            }
            return """{"$identity":{"automaticSpends":[$spends],"endedAllowanceIds":${Json.encodeToString(ended)},""" +
                """"groups":[{"id":"g","counterparty":"$SAVED","allowanceIds":${Json.encodeToString(ids)}}]}}"""
        }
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
    private val requests = mock<PaykitWalletRequests>()
    private var now = Instant.parse(NOW)
    private val clock = object : Clock {
        override fun now() = this@PaykitLegacyImportTest.now
    }
    private val reader = Reader()
    private val list = ContactList()
    private val activityRepo = mock<ActivityRepo>()
    private lateinit var usdtContacts: PaykitUsdtContacts
    private lateinit var sentReceipts: PaykitReceipts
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
        var secretKey: () -> String? = { SECRET_KEY }
        var beforeChange: suspend (String) -> Unit = {}
        var onDeletedRead: () -> Unit = {}
        var isCurrent = true
        var isReadable = true

        /** Everything done to the list, in order, with the names saved by then. */
        val changes = mutableListOf<String>()

        override val publicKey = ACCOUNT
        override suspend fun secretKey() = secretKey.invoke()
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

        override suspend fun reload(): Boolean {
            changes += "reload"
            return isReadable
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
        whenever { wallet.blockedPeers() }.thenAnswer { list.blocked }
        keep(export = false)
        val usdtFile = PaykitJsonFile(folder.root.resolve("usdt.json"), PaykitUsdtContacts.serializer) { emptyMap() }
        usdtContacts = PaykitUsdtContacts(usdtFile, identity = { ACCOUNT })
        val receipts = ListSerializer(PaykitReceipt.serializer())
        sentReceipts = PaykitReceipts(PaykitJsonFile(folder.root.resolve("receipts.json"), receipts) { emptyList() })
        sut = createSut()
    }

    private fun createSut() = PaykitLegacyImport(
        reader = reader,
        wallet = wallet,
        walletBackup = walletBackup,
        usdtContacts = usdtContacts,
        sentReceipts = sentReceipts,
        activityRepo = { activityRepo },
        requests = { requests },
        backupRepo = { backupRepo },
        connectivityRepo = connectivityRepo,
        keychain = keychain,
        json = json,
        clock = clock,
    )

    private fun keep(
        export: Boolean,
        usdt: String? = null,
        allowances: String? = null,
        subscriptions: Map<String, JsonElement> = emptyMap(),
        sentReceipts: String? = null,
    ) {
        val sdkState = """{"sdkState":"00ff","consumedPrivatePaymentListVersions":{}}""".takeIf { export }
        val payments = PaykitPaymentStateBackup(
            subscriptions = subscriptions,
            usdt = usdt?.let(Json::parseToJsonElement),
            allowances = allowances?.let(Json::parseToJsonElement),
            sentReceipts = sentReceipts?.let(Json::parseToJsonElement),
        )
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
        val row = """"contact":"$SAVED","value":"12.34","asset":"usd","at":1782133200000"""
        val rows = """{"a1":{$row,"kind":"paid","paidFor":"r1"},"a2":{$row,"kind":"pending","paidFor":"r2"}}"""
        assertEquals<JsonElement>(
            Json.parseToJsonElement(
                """{"legacyImport":{"$identity":{"names":{"$SAVED":"Alex work"},"rows":$rows,"done":true}}}"""
            ),
            Json.encodeToJsonElement(walletBackup.load()),
        )
        verify(requests).notifyChanged()
        assertTrue(sut.areBlocksIn())
        // Nothing was paid, sent, accepted or withdrawn: the wallet itself was only asked who is on its list.
        assertEquals(setOf("getOpenToken", "peers"), mockingDetails(wallet).invocations.map { it.method.name }.toSet())

        openToken.value = 2
        assertFalse(sut.areBlocksIn())
        assertTrue(sut.run(list))
        assertTrue(sut.areBlocksIn())
        assertEquals(1, reader.fetches.size)
        verify(requests, description("Nothing changed in the wallet at the later launch")).reloadNow()
        verify(requests, description("Only the import did")).notifyChanged()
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
    fun `contacts saved before one of the same ten fails are shown at once`() = test {
        val other = PubkyPublicKeyFormat.fromBytes(ByteArray(32) { 7 })!!
        reader.server = { state(CURRENT.contacts + contact(other, null)) }
        list.beforeChange = { if (it == other) throw AppError("refused") }

        assertFailsWith<AppError> { sut.run(list) }

        assertEquals(listOf("reload", "add $SAVED ${names()}", "reload"), list.changes)
    }

    @Test
    fun `a contact refused for good holds up nobody of the next ten, nor the receipts sent on 3_2`() = test {
        val others = (1..11).map { n -> PubkyPublicKeyFormat.fromBytes(ByteArray(32) { n.toByte() })!! }
        keepReceipts()
        reader.server = { state(others.map { contact(it, null) }, receipts = RECEIPTS.take(2)) }
        receivedOn32()
        // Saved in this order, ten at a time.
        val refused = WalletException.Permanent(mock<WalletFailure>())
        list.beforeChange = { if (it == others.first()) throw refused }

        assertFalse(sut.run(list))

        assertEquals(PaykitReceiptStatus.SENT, sentReceipts.statuses.first()[LIGHTNING])
        assertEquals(setOf(others.last()), list.contacts)
        assertEquals(List(3) { "reload" }, list.changes.filter { it == "reload" })
        assertFalse(isDone())

        list.beforeChange = {}
        assertTrue(sut.run(list))

        assertEquals(others.toSet(), list.contacts)
        assertTrue(isDone())
    }

    @Test
    fun `an import asks for nobody of the next ten once the connection or the contacts are lost`() = test {
        val others = (1..11).map { n -> PubkyPublicKeyFormat.fromBytes(ByteArray(32) { n.toByte() })!! }
        reader.server = { state(others.map { contact(it, null) }) }
        val ends = listOf(
            WalletException.RetryLater(mock<WalletFailure>()) to true,
            AppError("signed out") to true,
            WalletException.Permanent(mock<WalletFailure>()) to false,
        )
        for ((error, isReadable) in ends) {
            val asked = mutableListOf<String>()
            list.changes.clear()
            list.isReadable = isReadable
            list.beforeChange = {
                asked += it
                throw error
            }

            assertEquals(error, assertFails { sut.run(list) })

            assertEquals(listOf(others.first()), asked)
            assertEquals(listOf("reload", "reload"), list.changes)
            assertEquals(emptySet(), list.contacts)
            assertFalse(isDone())
        }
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
        val identity = PubkyPublicKeyFormat.toBytes(ACCOUNT)!!
        // Signed out or wiped, and maybe signed in again: before the state is there, and once the blocks are in.
        listOf(0L, 2L).forEach { now ->
            walletBackup.update { PaykitWalletBackup() }
            openToken.value = 1
            reader.server = {
                openToken.value = now
                state(emptyList())
            }
            assertFails { sut.run(list) }
            assertTrue(walletBackup.load().isEmpty)

            openToken.value = 1
            reader.server = { CURRENT }
            list.blocked = emptySet()
            list.beforeChange = { if (it == BLOCKED) openToken.value = now }
            assertFails { sut.run(list) }

            // All that is kept is what the homeserver held, read while the wallet was still open.
            val state = assertNotNull(walletBackup.load().legacyState(identity))
            assertEquals(PaykitWalletBackup().withLegacyState(identity, state), walletBackup.load())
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
    fun `a homeserver state unreadable for a day is waited for no longer and the backup's copy counts`() = test {
        keep(export = true)
        reader.export = { UPLOADED }
        reader.server = { unavailable() }
        assertFalse(sut.run(list))

        now += 23.hours
        sut = createSut()
        assertFalse(sut.run(list))
        assertEquals(emptySet(), list.blocked)
        assertFalse(sut.areBlocksIn())

        now += 1.hours
        assertTrue(sut.run(list))
        assertEquals(setOf(SAVED, REMOVED), list.contacts)
        assertEquals(setOf(BLOCKED), list.blocked)
        assertTrue(sut.areBlocksIn())
        assertFalse(isDone(), "The next start tries again")

        openToken.value = 2
        reader.server = { CURRENT }
        assertTrue(sut.run(list))
        assertEquals(setOf(REMOVED, BLOCKED), list.blocked)
        assertTrue(isDone())
    }

    @Test
    fun `a wallet backup unreadable for a day is waited for no longer, whatever the homeserver says`() = test {
        whenever { backupRepo.keepPaykitLegacyBackup() }.thenReturn(Result.failure(AppError("damaged")))
        reader.server = { unavailable() }
        assertFails { sut.run(list) }
        assertFalse(sut.areBlocksIn())

        now += 1.days
        assertTrue(sut.run(list))
        assertTrue(sut.areBlocksIn())
        assertEquals(emptySet(), list.contacts + list.blocked)
        assertFalse(isDone())

        openToken.value = 2
        reader.server = { CURRENT }
        assertTrue(sut.run(list))
        assertEquals(setOf(SAVED), list.contacts)
        assertEquals(setOf(REMOVED, BLOCKED), list.blocked)
        assertFalse(isDone(), "The backup's part is still missing")

        openToken.value = 3
        keep(export = false)
        assertTrue(sut.run(list))
        assertTrue(isDone())
    }

    @Test
    fun `only a try that could have read something counts for the day of waiting`() = test {
        reader.server = { unavailable() }
        isOnline.value = ConnectivityState.DISCONNECTED
        assertFalse(sut.run(list))
        assertTrue(walletBackup.load().isEmpty)

        now += 2.days
        isOnline.value = ConnectivityState.CONNECTED
        assertFailsWith<LegacyPaykitBackupException> { sut.run(list) }
        assertFalse(sut.areBlocksIn())

        now += 2.days
        isOnline.value = ConnectivityState.DISCONNECTED
        assertFalse(sut.run(list))
        assertFalse(sut.areBlocksIn(), "Offline nothing changes")
    }

    @Test
    fun `once the homeserver was read the backup's older copy never counts again`() = test {
        // Since that copy the user unblocked one person, deleted another, and paid for a subscription.
        val read = state(
            listOf(contact(SAVED, "Alex work"), contact(BLOCKED, "Back")),
            REMOVED,
            attempts = listOf(legacyAttempt("a1", SAVED, "r1", JUNE)),
        )
        val laterAnswers = listOf<() -> LegacyPaykitBackup?>(
            { unavailable() },
            { throw LegacyPaykitBackupException.InvalidBackup() },
            { null },
        )
        val cases = listOf(REMOVED, BLOCKED).flatMap { stop -> laterAnswers.map { stop to it } }
        keep(export = true)
        reader.export = { UPLOADED }
        cases.forEachIndexed { index, (stop, answer) ->
            val name = "case $index"
            startAnew()
            reader.server = { unavailable() }
            assertFalse(sut.run(list), name)

            reader.server = { read }
            list.beforeChange = { if (it == stop) throw AppError("cut short") }
            assertFailsWith<AppError>(name) { sut.run(list) }

            list.beforeChange = {}
            reader.server = { answer() }
            now += 2.days
            sut = createSut()
            assertTrue(sut.run(list), name)

            assertPeers(setOf(SAVED, BLOCKED), setOf(REMOVED), name)
            assertEquals(setOf("a1"), sut.payments(ACCOUNT)?.keys, name)
            assertTrue(sut.areBlocksIn(), name)
            assertFalse(isDone(), "The next start asks the homeserver again: $name")
            val plans = assertNotNull(sut.endedPlans.value, name)
            sut.tellEndedPlans(plans) {}

            reader.server = { read }
            sut = createSut()
            assertTrue(sut.run(list), name)
            assertTrue(isDone(), name)
            assertNull(readState(), "Not needed any more: $name")
        }
    }

    @Test
    fun `what the user's other phone read on the homeserver counts here until this one read it`() = test {
        // As both apps write it.
        val payment = """{"contact":"$SAVED","value":"12.34","asset":"usd","at":1782133200000,"kind":"paid",""" +
            """"paidFor":"r1|1780272000000|1782864000000"}"""
        val read = """{"contacts":{"$SAVED":"Alex","$BLOCKED":""},"blocked":["$REMOVED"],""" +
            """"payments":{"a1":$payment},"hadSubscription":true}"""
        val identity = PubkyPublicKeyFormat.toBytes(ACCOUNT)!!.toHex()
        val state = Json.encodeToString(read)
        val otherPhones =
            Json.decodeFromString<PaykitWalletBackup>("""{"legacyImport":{"$identity":{"state":$state}}}""")
        keep(export = true)
        reader.export = { UPLOADED }
        reader.server = { unavailable() }
        walletBackup.update { it + otherPhones }

        assertTrue(sut.run(list))

        assertPeers(setOf(SAVED, BLOCKED), setOf(REMOVED))
        assertEquals(setOf("a1"), sut.payments(ACCOUNT)?.keys)

        startAnew()
        reader.server = {
            state(
                listOf(contact(SAVED, "Alex"), contact(BLOCKED, null)),
                REMOVED,
                attempts = listOf(legacyAttempt("a1", SAVED, "r1", JUNE)),
            )
        }
        list.beforeChange = { throw AppError("cut short") }
        assertFailsWith<AppError> { sut.run(list) }
        assertEquals(Json.parseToJsonElement(read), readState())

        startAnew()
        reader.server = { UPLOADED }
        assertFailsWith<AppError> { sut.run(list) }
        walletBackup.update { it + otherPhones }
        list.beforeChange = {}
        reader.server = { unavailable() }
        sut = createSut()
        assertTrue(sut.run(list))
        assertPeers(setOf(SAVED, REMOVED), setOf(BLOCKED), "None of the other phone's")
    }

    private suspend fun startAnew() {
        walletBackup.update { PaykitWalletBackup() }
        list.contacts = emptySet()
        list.blocked = emptySet()
        now = Instant.parse(NOW)
        sut = createSut()
    }

    private fun assertPeers(contacts: Set<String>, blocked: Set<String>, message: String? = null) =
        assertEquals(contacts to blocked, list.peers().let { it.contacts to it.blocked }, message)

    // What the wallet backup holds of the homeserver's state.
    private fun readState(): JsonElement? {
        val identity = PubkyPublicKeyFormat.toBytes(ACCOUNT)!!.toHex()
        val imports = Json.encodeToJsonElement(walletBackup.load()).jsonObject["legacyImport"]?.jsonObject
        val state = imports?.get(identity)?.jsonObject?.get("state")
        return state?.let { Json.parseToJsonElement(it.jsonPrimitive.content) }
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
    fun `another phone's copy doesn't make whom the user added here a contact of 3_2 again`() = test {
        keep(export = true)
        reader.export = { UPLOADED }
        reader.server = { unavailable() }
        sut.run(list)
        val copy = walletBackup.load()
        sut.forget(ACCOUNT, setOf(REMOVED))
        walletBackup.update { it + copy }
        assertEquals(setOf(SAVED), names().keys)

        sut = createSut()
        reader.server = { CURRENT }
        assertTrue(sut.run(list))

        assertEquals(setOf(SAVED, REMOVED), list.contacts)
        assertEquals(setOf(BLOCKED), list.blocked)
    }

    @Test
    fun `whom the user couldn't add after all is a contact of 3_2 again, with the name from there`() = test {
        keep(export = true)
        reader.export = { UPLOADED }
        reader.server = { unavailable() }
        sut.run(list)

        sut.forget(ACCOUNT, setOf(REMOVED))
        assertEquals(setOf(SAVED), names().keys)
        sut.remember(ACCOUNT, setOf(REMOVED))

        assertEquals(mapOf(SAVED to "Alex", REMOVED to "Robin"), names())
    }

    /** An import would block them. */
    @Test
    fun `that the user adds someone fails while it can't be saved, unless what is saved is damaged`() = test {
        whenever(keychain.loadString(any())).thenAnswer { throw AppError("locked") }
        assertFailsWith<AppError> { sut.forget(ACCOUNT, setOf(REMOVED)) }
        // It is only for the name they had, and what the user sees failed before.
        sut.remember(ACCOUNT, setOf(REMOVED))

        // No later try reads it, nor does an import.
        doReturn("damaged").whenever(keychain).loadString(any())
        sut.forget(ACCOUNT, setOf(REMOVED))
    }

    @Test
    fun `a seller the Shop import added is blocked all the same, unless the user adds them too`() = test {
        list.contacts = setOf(REMOVED, BLOCKED)
        sut.noteSellers(ACCOUNT, setOf(REMOVED, BLOCKED))
        sut.forget(ACCOUNT, setOf(BLOCKED))
        reader.server = { CURRENT }

        assertTrue(sut.run(list))

        assertEquals(setOf(REMOVED), list.blocked)
        assertEquals(setOf(SAVED, BLOCKED), list.peers().contacts)
    }

    @Test
    fun `once the import is done only whom it took over is noted as added by the user`() = test {
        reader.server = { CURRENT }
        sut.run(list)
        val done = walletBackup.load()

        sut.forget(ACCOUNT, setOf(BLOCKED))
        assertEquals(done, walletBackup.load())

        sut.forget(ACCOUNT, setOf(SAVED))
        assertEquals(emptyMap(), names())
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
        assertEquals(emptyMap(), names())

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
        list.secretKey = { null }
        keep(export = true)
        reader.export = { UPLOADED }

        assertTrue(sut.run(list))

        assertEquals(emptyList(), reader.fetches)
        assertEquals(setOf(SAVED, REMOVED), list.contacts)
        assertEquals(setOf(BLOCKED), list.blocked)
        assertTrue(isDone())
    }

    @Test
    fun `a state read before is final too once Ring doesn't share the key`() = test {
        reader.server = { CURRENT }
        list.beforeChange = { if (it == SAVED) throw AppError("cut short") }
        assertFailsWith<AppError> { sut.run(list) }

        list.beforeChange = {}
        list.secretKey = { null }
        assertTrue(sut.run(list))

        assertEquals(setOf(SAVED), list.contacts)
        assertTrue(isDone())
    }

    @Test
    fun `while Ring is away the older copy blocks nobody, and the homeserver is asked at the next start`() = test {
        keep(export = true)
        reader.export = { UPLOADED }
        list.secretKey = { throw AppError("Ring unavailable") }

        assertFalse(sut.run(list))

        assertEquals(emptyList(), reader.fetches)
        assertEquals(setOf(SAVED, REMOVED), list.contacts)
        assertEquals(emptySet(), list.blocked)
        assertFalse(sut.areBlocksIn())
        assertFalse(isDone())

        // After that backup one contact was deleted on 3.2, the blocked one added back and a request paid.
        openToken.value = 2
        sut = createSut()
        list.secretKey = { SECRET_KEY }
        reader.server = {
            state(CURRENT.contacts + contact(BLOCKED, "Bob"), REMOVED, attempts = CURRENT.paymentAttempts)
        }
        assertTrue(sut.run(list))

        assertEquals(setOf(SAVED, BLOCKED), list.peers().contacts)
        assertEquals(setOf(REMOVED), list.blocked)
        assertEquals(setOf("a1", "a2"), sut.payments(ACCOUNT)?.keys)
        assertTrue(isDone())
    }

    @Test
    fun `a sign-out while the key is read ends the import`() = test {
        keep(export = true)
        reader.export = { UPLOADED }
        list.secretKey = {
            list.isCurrent = false
            throw AppError("Signed out")
        }

        assertFails { sut.run(list) }

        assertEquals(emptyList(), list.changes)
        assertEquals(emptyMap(), names())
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
    fun `the payments are kept even when no contact is, and those of people blocked now don't show`() = test {
        val received = legacyReceipt("s2", REMOVED, preparedLocally = true)
        reader.server = { state(emptyList(), attempts = CURRENT.paymentAttempts, receipts = listOf(received)) }

        assertTrue(sut.run(list))

        assertEquals(setOf("a1", "a2", "s2"), sut.payments(ACCOUNT)?.keys)
        assertEquals(LegacyPaykitPayment.Kind.RECEIVED, sut.payments(ACCOUNT)?.get("s2")?.kind)
        assertEquals(emptyMap(), sut.payments(SAVED), "Another identity's are never this one's")

        list.blocked = setOf(SAVED)
        assertEquals(setOf("s2"), sut.payments(ACCOUNT)?.keys)
    }

    @Test
    fun `the payments are listed without asking the server, once the wallet knows who is blocked`() = test {
        reader.server = { CURRENT }
        assertTrue(sut.run(list))
        whenever { wallet.peers() }.thenAnswer { error("offline") }

        assertEquals(setOf("a1", "a2"), sut.payments(ACCOUNT)?.keys)

        whenever { wallet.blockedPeers() }.thenReturn(null)
        assertNull(sut.payments(ACCOUNT), "There are some, which nobody may show yet")
        assertEquals(emptyMap(), sut.payments(SAVED), "There are none")
    }

    @Test
    fun `payments that would never show don't have the list wait for who is blocked`() = test {
        val identity = PubkyPublicKeyFormat.toBytes(ACCOUNT)!!
        val rows = listOf("failed", "later").associateWith {
            Json.parseToJsonElement("""{"contact":"$SAVED","value":"1","asset":"usd","at":1,"kind":"$it"}""")
        }
        walletBackup.update { it.withLegacyRows(identity, rows).withLegacyImportDone(identity) }
        whenever { wallet.blockedPeers() }.thenReturn(null)

        assertEquals(emptyMap(), sut.payments(ACCOUNT))
    }

    /** The wallet can be read before the import ends, and an empty list says that nothing was paid. */
    @Test
    fun `the list waits for payments the import can still bring, and is told when it can't`() = test {
        reader.server = {
            assertNull(sut.payments(ACCOUNT), "While it runs")
            CURRENT.copy(paymentAttempts = emptyList(), receipts = emptyList())
        }
        assertNull(sut.payments(ACCOUNT), "Before it runs")
        assertEquals(emptyMap(), sut.payments(ACCOUNT, isLeftOut = true), "It never runs without a sign-in")

        assertTrue(sut.run(list))
        assertEquals(emptyMap(), sut.payments(ACCOUNT))
        verify(requests).notifyChanged()

        openToken.value = 2
        assertEquals(emptyMap(), sut.payments(ACCOUNT), "Once done, a later start waits for nothing")
        assertTrue(sut.run(list))

        openToken.value = 0
        walletBackup.update { PaykitWalletBackup() }
        assertEquals(emptyMap(), sut.payments(ACCOUNT), "No wallet is open")
    }

    @Test
    fun `the list is told when the wallet's other phone had done the import it waits for`() = test {
        reader.server = { unavailable() }
        assertFailsWith<LegacyPaykitBackupException> { sut.run(list) }
        assertNull(sut.payments(ACCOUNT))

        walletBackup.update { it.withLegacyImportDone(PubkyPublicKeyFormat.toBytes(ACCOUNT)!!) }
        assertTrue(sut.run(list))
        assertEquals(emptyMap(), sut.payments(ACCOUNT))
        verify(requests).reloadNow()
    }

    @Test
    fun `the list is told of payments that a later try brings after its wait ended`() = test {
        reader.server = { CURRENT.copy(paymentAttempts = emptyList(), receipts = emptyList()) }
        list.beforeChange = { if (it == SAVED) throw AppError("cut short") }
        assertFailsWith<AppError> { sut.run(list) }
        assertEquals(emptyMap(), sut.payments(ACCOUNT))
        verify(requests).notifyChanged()

        list.beforeChange = {}
        reader.server = { CURRENT }
        assertTrue(sut.run(list))

        assertEquals(setOf("a1", "a2"), sut.payments(ACCOUNT)?.keys)
        verify(requests, times(2)).notifyChanged()
    }

    @Test
    fun `a list that waits is read again once the day is over`() = test {
        val end = now + 1.days
        assertNull(sut.payments(ACCOUNT), "Before the first try")
        reader.server = { unavailable() }
        assertFailsWith<LegacyPaykitBackupException> { sut.run(list) }
        now += 12.hours
        assertNull(sut.payments(ACCOUNT))
        verify(requests, times(2)).reloadAt(end.toEpochMilliseconds())

        now = end
        assertEquals(emptyMap(), sut.payments(ACCOUNT))
        verify(requests, times(2)).reloadAt(any())
    }

    @Test
    fun `the day the list waits also counts from a failure after the old data was read`() = test {
        reader.server = { CURRENT }
        list.onDeletedRead = {
            isOnline.value = ConnectivityState.DISCONNECTED
            throw AppError("offline")
        }
        assertFailsWith<AppError> { sut.run(list) }
        now += 1.days
        assertNull(sut.payments(ACCOUNT), "Offline")

        isOnline.value = ConnectivityState.CONNECTED
        list.onDeletedRead = { throw AppError("unavailable") }
        repeat(2) {
            assertFailsWith<AppError> { sut.run(list) }
            assertNull(sut.payments(ACCOUNT))
            now += 12.hours
        }
        assertEquals(emptyMap(), sut.payments(ACCOUNT))
        assertFailsWith<AppError> { sut.run(list) }
        assertEquals(emptyMap(), sut.payments(ACCOUNT))

        list.onDeletedRead = {}
        assertTrue(sut.run(list))
        assertEquals(setOf("a1", "a2"), sut.payments(ACCOUNT)?.keys)
    }

    @Test
    fun `the list waits a day at most for an import that can't reach something, and says so`() = test {
        val isUnreached = mutableListOf<Boolean>()
        val collecting = launch { sut.isUnreached.collect { isUnreached += it } }
        runCurrent()
        assertEquals(listOf(false), isUnreached)

        reader.server = { unavailable() }
        assertFailsWith<LegacyPaykitBackupException> { sut.run(list) }
        runCurrent()
        assertEquals(listOf(false, true), isUnreached)
        assertNull(sut.payments(ACCOUNT))

        isOnline.value = ConnectivityState.DISCONNECTED
        assertFalse(sut.run(list))
        assertNull(sut.payments(ACCOUNT))
        now += 1.days
        assertEquals(emptyMap(), sut.payments(ACCOUNT))
        now -= 1.days

        isOnline.value = ConnectivityState.CONNECTED
        reader.server = {
            runCurrent()
            assertEquals(listOf(false, true), isUnreached, "Also while it is tried again")
            CURRENT
        }
        assertTrue(sut.run(list))
        runCurrent()
        assertEquals(listOf(false, true, false), isUnreached)
        assertEquals(setOf("a1", "a2"), sut.payments(ACCOUNT)?.keys)
        collecting.cancelAndJoin()
    }

    @Test
    fun `the list waits for no payments that no later try reads`() = test {
        val damaged = LegacyPaykitBackupException.InvalidBackup()
        for ((index, sources) in listOf(false, true).withIndex()) {
            openToken.value = index + 1L
            keep(export = sources)
            reader.server = { throw damaged }
            assertNull(sut.payments(ACCOUNT))
            repeat(2) { assertFailsWith<LegacyPaykitBackupException> { sut.run(list) } }
            assertEquals(emptyMap(), sut.payments(ACCOUNT))
            assertFalse(sut.isUnreached.first())
            verify(requests, times(index + 1)).notifyChanged()
        }

        openToken.value = 3
        reader.server = { unavailable() }
        assertFailsWith<LegacyPaykitBackupException> { sut.run(list) }
        assertNull(sut.payments(ACCOUNT), "The backup's copy is damaged, but the homeserver may still answer")
        assertTrue(sut.isUnreached.first())

        openToken.value = 4
        reader.server = { throw damaged }
        whenever { backupRepo.keepPaykitLegacyBackup() }.thenReturn(Result.failure(AppError("offline")))
        assertFails { sut.run(list) }
        assertNull(sut.payments(ACCOUNT), "The backup may still have a copy")
    }

    @Test
    fun `a payment of a kind this version doesn't know is kept and not shown`() = test {
        val identity = PubkyPublicKeyFormat.toBytes(ACCOUNT)!!
        val later = Json.parseToJsonElement("""{"contact":"$SAVED","value":"1","asset":"usd","at":1,"kind":"later"}""")
        walletBackup.update { it.withLegacyRows(identity, mapOf("later" to later)) }
        reader.server = { CURRENT }

        sut.run(list)

        assertEquals(setOf("a1", "a2"), sut.payments(ACCOUNT)?.keys)
        assertEquals(later, walletBackup.load().legacyRows(identity)["later"])
    }

    @Test
    fun `a payment pending in the older copy ends as the homeserver tells, and a paid one stays paid`() = test {
        fun payments(vararg outcomes: Pair<String, LegacyPaykitPaymentOutcome>) =
            state(emptyList(), attempts = outcomes.map { (id, outcome) -> legacyAttempt(id, SAVED, outcome = outcome) })
        suspend fun kinds() = sut.payments(ACCOUNT).orEmpty().mapValues { it.value.kind }
        val (paid, open) = LegacyPaykitPaymentOutcome.SUCCEEDED to LegacyPaykitPaymentOutcome.UNRESOLVED
        keep(export = true)
        reader.export = { payments("failed" to open, "paid" to open) }
        reader.server = { unavailable() }
        sut.run(list)
        assertEquals(setOf(LegacyPaykitPayment.Kind.PENDING), kinds().values.toSet())

        // The backup can't be read this time, so the import isn't done and runs again.
        whenever { backupRepo.keepPaykitLegacyBackup() }.thenReturn(Result.failure(AppError("offline")))
        reader.server = { payments("failed" to LegacyPaykitPaymentOutcome.FAILED, "paid" to paid) }
        openToken.value = 2
        sut.run(list)
        assertEquals(mapOf("paid" to LegacyPaykitPayment.Kind.PAID), kinds())
        assertFalse(isDone())

        // The older copy still says so.
        keep(export = true)
        reader.server = { unavailable() }
        openToken.value = 3
        sut.run(list)
        assertEquals(mapOf("paid" to LegacyPaykitPayment.Kind.PAID), kinds())
    }

    private fun LegacyPaykitBackup.rows() = payments().mapValues { json.encodeToJsonElement(it.value) }

    @Test
    fun `a payment two copies have under different IDs shows once, whichever came first`() = test {
        val identity = PubkyPublicKeyFormat.toBytes(ACCOUNT)!!
        // The same period, written another way.
        val sameJune = "2026-06-01T02:00:00+02:00" to "2026-06-30T20:00:00-04:00"
        for ((period, samePeriod) in listOf(null to null, JUNE to sameJune)) {
            // In the older copy a proof or a receipt tells that the attempt went through, in the newer one it failed.
            val attempt = legacyAttempt("b", SAVED, "r", period)
            val failed = attempt.copy(outcome = LegacyPaykitPaymentOutcome.FAILED)
            val older = state(emptyList(), attempts = listOf(attempt)).rows()
            val proven = legacyAttempt("proof", SAVED, "r", samePeriod)
            val withProof = state(emptyList(), attempts = listOf(failed, proven))
            val receipt = legacyReceipt("a", SAVED, "r", samePeriod, at = "2026-06-22T13:00:01Z")
            val withReceipt = state(emptyList(), attempts = listOf(failed), receipts = listOf(receipt))
            for (newer in listOf(withProof.rows(), withReceipt.rows())) {
                for ((first, second) in listOf(older to newer, newer to older)) {
                    val (here, other) = listOf(first, second).map { PaykitWalletBackup().withLegacyRows(identity, it) }
                    for (joined in listOf(here + other, here.withLegacyRows(identity, second))) {
                        walletBackup.update { joined }

                        assertEquals(setOf("b"), sut.payments(ACCOUNT)?.keys, "The earlier one, then the lower ID")
                        assertEquals(newer.keys, joined.legacyRows(identity).keys, "Both stay saved")
                    }
                }
            }
        }
    }

    @Test
    fun `a pending payment shows until a paid one for the same is there, whichever copy has it`() = test {
        val identity = PubkyPublicKeyFormat.toBytes(ACCOUNT)!!
        val open = LegacyPaykitPaymentOutcome.UNRESOLVED
        for (period in listOf(null, JUNE)) {
            val pending = listOf("a", "b").map { legacyAttempt(it, SAVED, "r", period, outcome = open) }
            val older = state(emptyList(), attempts = pending).rows()
            walletBackup.update { it.withLegacyRows(identity, older) }
            assertEquals(setOf("a", "b"), sut.payments(ACCOUNT)?.keys, "Neither is known to be the other")

            val others = listOf(
                legacyAttempt("other contact", REMOVED, "r", period),
                legacyAttempt("other request", SAVED, "r2", period),
                legacyAttempt("other period", SAVED, "r", "2026-06-01T00:00:00Z" to "2026-06-08T00:00:00Z"),
            )
            val newer = state(emptyList(), attempts = others + legacyAttempt("c", SAVED, "r", period)).rows()
            for ((first, second) in listOf(older to newer, newer to older)) {
                val (here, other) = listOf(first, second).map { PaykitWalletBackup().withLegacyRows(identity, it) }
                for (joined in listOf(here + other, here.withLegacyRows(identity, second))) {
                    walletBackup.update { joined }

                    assertEquals(newer.keys, sut.payments(ACCOUNT)?.keys)
                    assertEquals(older.keys + newer.keys, joined.legacyRows(identity).keys, "All stay saved")
                }
            }

            walletBackup.update { PaykitWalletBackup().withLegacyRows(identity, older + newer.minus("c")) }
            assertEquals(older.keys + newer.keys - "c", sut.payments(ACCOUNT)?.keys, "Only one for the same counts")
            walletBackup.update { PaykitWalletBackup() }
        }
    }

    @Test
    fun `payments for something else or not known what for all show`() = test {
        val identity = PubkyPublicKeyFormat.toBytes(ACCOUNT)!!
        val july = "2026-07-01T00:00:00Z" to "2026-08-01T00:00:00Z"
        val shorter = JUNE.copy(second = "2026-06-08T00:00:00Z")
        val old = state(
            emptyList(),
            attempts = listOf(
                legacyAttempt("june", SAVED, "r", JUNE),
                legacyAttempt("july", SAVED, "r", july),
                legacyAttempt("week", SAVED, "r", shorter),
                legacyAttempt("once", SAVED, "r"),
                legacyAttempt("other request", SAVED, "r2"),
                legacyAttempt("other contact", REMOVED, "r"),
            ),
            receipts = listOf(legacyReceipt("received", SAVED, "r", JUNE, preparedLocally = true)),
        )
        // As a build before this one saved them.
        val earlier = state(emptyList(), attempts = listOf("x", "y").map { legacyAttempt(it, SAVED, "r") }).rows()
            .mapValues { JsonObject(it.value.jsonObject - "paidFor") }

        walletBackup.update { it.withLegacyRows(identity, old.rows() + earlier) }

        assertEquals(old.payments().keys + setOf("x", "y"), sut.payments(ACCOUNT)?.keys)
    }

    @Test
    fun `only who had a running subscription or allowance is told`() = test {
        val june = listOf(legacyAttempt("a", SAVED, "r", JUNE))
        val april = listOf(legacyAttempt("a", SAVED, "r", "2026-04-01T00:00:00Z" to "2026-05-01T00:00:00Z"))
        fun ended(contact: String) = listOf("$contact/1")
        val cases = listOf(
            Triple("nothing", CURRENT, null) to false,
            Triple("a subscription", state(emptyList(), attempts = june), null) to true,
            Triple("one that ended", state(emptyList(), attempts = april), null) to false,
            Triple("an allowance", CURRENT, allowances(ids = listOf("1", "2"), ended = ended(SAVED))) to true,
            Triple("an ended one", CURRENT, allowances(ids = listOf("1"), ended = ended(SAVED))) to false,
            Triple("an ID ended with another", CURRENT, allowances(ids = listOf("1"), ended = ended(BLOCKED))) to true,
            Triple("one the payee asked for", CURRENT, allowances(paid = listOf("1"))) to true,
            Triple("the same, ended", CURRENT, allowances(paid = listOf("1"), ended = ended(SAVED))) to false,
            Triple("another identity's", CURRENT, allowances(SAVED, listOf("1"))) to false,
            Triple("one that can't be decoded", CURRENT, """{"$ACCOUNT":{"groups":1}}""") to false,
        )
        cases.forEachIndexed { index, (case, isDue) ->
            val (name, old, allowances) = case
            walletBackup.update { PaykitWalletBackup() }
            keep(export = false, allowances = allowances)
            reader.server = { old }
            sut = createSut()
            openToken.value = index + 1L

            assertTrue(sut.run(list), name)

            assertEquals(isDue, sut.endedPlans.value != null, name)
            assertEquals(!isDue, isDone(), name)
            assertTrue(sut.areBlocksIn(), "The Shop import waits for no notice: $name")
        }
    }

    @Test
    fun `who accepted a subscription is told also when its periods were paid by hand, and for open requests nobody`() =
        test {
            val request = """{"paymentRequestId":"r","counterparty":"$SAVED"}"""
            val accepted = """{"acceptances":[{"id":$request,"acceptedAt":"2026-01-19T12:00:00Z"}]}"""
            val proposed = """{"acceptances":[],"presentedProposalIds":[$request]}"""
            val cases = listOf(
                Triple(ACCOUNT, accepted, true),
                Triple(SAVED, accepted, false),
                Triple(ACCOUNT, proposed, false),
                Triple(ACCOUNT, """{"acceptances":1}""", false),
            )
            cases.forEachIndexed { index, (identity, subscription, isDue) ->
                walletBackup.update { PaykitWalletBackup() }
                keep(export = false, subscriptions = mapOf(identity to Json.parseToJsonElement(subscription)))
                // One paid request, one still open, and no payment of a period.
                reader.server = { CURRENT }
                sut = createSut()
                openToken.value = index + 1L

                assertTrue(sut.run(list))

                assertEquals(isDue, sut.endedPlans.value != null, "$identity $subscription")
                assertEquals(!isDue, isDone(), "$identity $subscription")
            }
        }

    @Test
    fun `a notice due is shown once, and the import is done with it`() = test {
        keep(export = false, allowances = allowances(ids = listOf("1")))
        reader.server = { CURRENT }
        sut.run(list)
        assertFalse(isDone())

        // The app closed behind the PIN screen: the next start finds it due again.
        sut = createSut()
        sut.run(list)
        val plans = sut.endedPlans.value!!
        assertEquals(ACCOUNT, plans.publicKey)
        var shown = 0
        repeat(2) {
            sut.tellEndedPlans(plans) {
                shown++
                assertFalse(isDone())
            }
        }

        assertEquals(1, shown)
        assertNull(sut.endedPlans.value)
        assertTrue(isDone())
        assertTrue(walletBackup.load().isLegacyNoticeShown(PubkyPublicKeyFormat.toBytes(ACCOUNT)!!))
    }

    @Test
    fun `a notice counts as shown only once it is on screen, and an import doesn't wait for that`() = test {
        val identity = PubkyPublicKeyFormat.toBytes(ACCOUNT)!!
        keep(export = false, allowances = allowances(ids = listOf("1")))
        reader.server = { CURRENT }
        sut.run(list)
        val waiting = launch { sut.tellEndedPlans(sut.endedPlans.value!!) { awaitCancellation() } }
        runCurrent()

        sut.forget(ACCOUNT, setOf(SAVED))
        assertFalse(walletBackup.load().isLegacyNoticeShown(identity))

        // The app is killed while another toast is in front of it: the next start finds it due again.
        waiting.cancelAndJoin()
        assertFalse(walletBackup.load().isLegacyNoticeShown(identity))
        assertFalse(isDone())
        sut = createSut()
        assertTrue(sut.run(list))
        val isOnScreen = CompletableDeferred<Unit>()
        val telling = launch { sut.tellEndedPlans(sut.endedPlans.value!!) { isOnScreen.await() } }
        runCurrent()
        assertFalse(isDone())
        isOnScreen.complete(Unit)
        telling.join()
        assertTrue(walletBackup.load().isLegacyNoticeShown(identity))

        // Killed after that, it isn't due any more.
        sut = createSut()
        assertTrue(sut.run(list))
        assertNull(sut.endedPlans.value)
        assertTrue(isDone())
    }

    @Test
    fun `a notice that waits over the end of the period stays due`() = test {
        // Only a payment tells of the subscription, which counts as running for one more period.
        keep(export = false)
        reader.server = { state(emptyList(), attempts = listOf(legacyAttempt("a", SAVED, "r", JUNE))) }
        now = Instant.parse("2026-07-30T23:59:59Z")
        sut.run(list)
        assertNotNull(sut.endedPlans.value)

        now = Instant.parse("2026-07-31T00:00:01Z")
        sut = createSut()
        sut.run(list)
        sut.tellEndedPlans(assertNotNull(sut.endedPlans.value)) {}
        assertTrue(isDone())
    }

    @Test
    fun `a notice that waits while the app is wiped saves nothing`() = test {
        keep(export = false, allowances = allowances(ids = listOf("1")))
        reader.server = { CURRENT }
        sut.run(list)
        val isOnScreen = CompletableDeferred<Unit>()
        val telling = launch { sut.tellEndedPlans(sut.endedPlans.value!!) { isOnScreen.await() } }
        runCurrent()

        sut.resetForWipe()
        isOnScreen.complete(Unit)
        telling.join()

        assertFalse(isDone())
        assertFalse(walletBackup.load().isLegacyNoticeShown(PubkyPublicKeyFormat.toBytes(ACCOUNT)!!))
    }

    @Test
    fun `a notice shown after an import from the older copy isn't shown again when the rest comes in`() = test {
        keep(export = true, allowances = allowances(ids = listOf("1")))
        reader.export = { UPLOADED }
        reader.server = { unavailable() }
        sut.run(list)
        sut.tellEndedPlans(sut.endedPlans.value!!) {}
        assertFalse(isDone())

        openToken.value = 2
        reader.server = { CURRENT }
        assertTrue(sut.run(list))

        assertNull(sut.endedPlans.value)
        assertTrue(isDone())
    }

    @Test
    fun `a notice closed while an import runs isn't due again`() = test {
        keep(export = true, allowances = allowances(ids = listOf("1")))
        reader.export = { UPLOADED }
        reader.server = { unavailable() }
        sut.run(list)

        var shown = 0
        reader.server = {
            sut.tellEndedPlans(sut.endedPlans.value!!) { shown++ }
            CURRENT
        }
        assertTrue(sut.run(list))

        assertEquals(1, shown)
        assertNull(sut.endedPlans.value)
        assertTrue(isDone())
    }

    @Test
    fun `a notice stays due while it can't be read whether it was shown`() = test {
        keep(export = false, allowances = allowances(ids = listOf("1")))
        reader.server = { CURRENT }
        sut.run(list)
        val key = Keychain.Key.PAYKIT_WALLET_BACKUP.name
        val saved = keychain.loadString(key)
        whenever(keychain.loadString(key)).thenThrow(IllegalStateException("locked")).thenReturn(saved)
        val plans = sut.endedPlans.value!!

        assertFails { sut.tellEndedPlans(plans) { error("The wallet's other phone may have shown it") } }
        assertEquals(plans, sut.endedPlans.value)

        var shown = 0
        sut.tellEndedPlans(plans) { shown++ }
        assertEquals(1, shown)
        assertNull(sut.endedPlans.value)
    }

    @Test
    fun `a notice due is dropped when another phone showed it, and by a wipe`() = test {
        val identity = PubkyPublicKeyFormat.toBytes(ACCOUNT)!!
        keep(export = false, allowances = allowances(ids = listOf("1")))
        reader.server = { CURRENT }
        sut.run(list)
        val plans = sut.endedPlans.value!!

        sut.resetForWipe()
        assertNull(sut.endedPlans.value)
        sut.tellEndedPlans(plans) { error("Shown after the wipe") }
        assertFalse(isDone(), "The next wallet still has its own import")

        openToken.value = 2
        sut.run(list)
        walletBackup.update { it.withLegacyNoticeShown(identity) }
        sut.tellEndedPlans(sut.endedPlans.value!!) { error("Shown twice") }
        assertTrue(isDone())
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

        val identity = PubkyPublicKeyFormat.toBytes(ACCOUNT)!!.toHex()
        val contacts = mapOf("here" to BLOCKED, "Quote" to SAVED, "0xab:1" to REMOVED)
        assertEquals(mapOf(identity to contacts), usdtContacts.backup())
    }

    @Test
    fun `USDT payments that can't be decoded don't hold the import up, nor take the others with them`() = test {
        val sent = """{"identity":"$ACCOUNT","quoteId":"quote","contact":"$SAVED"}"""
        val received = """{"identity":"$ACCOUNT","transferId":"0xab:1","requestId":{"counterparty":"$REMOVED"}}"""
        val cases = listOf(
            """{"attempts":[{"quoteId":1},$sent],"receipts":[1,$received]}""" to
                mapOf("quote" to SAVED, "0xab:1" to REMOVED),
            """{"attempts":1,"receipts":[$received]}""" to mapOf("0xab:1" to REMOVED),
            "[]" to emptyMap(),
        )
        val identity = PubkyPublicKeyFormat.toBytes(ACCOUNT)!!.toHex()
        cases.forEachIndexed { index, (usdt, expected) ->
            walletBackup.update { PaykitWalletBackup() }
            folder.root.resolve("usdt.json").delete()
            keep(export = false, usdt = usdt)
            reader.server = { CURRENT }
            openToken.value = index + 1L

            assertTrue(sut.run(list), usdt)

            assertEquals(expected, usdtContacts.backup()[identity].orEmpty(), usdt)
            assertTrue(isDone(), usdt)
        }
    }

    @Test
    fun `a payment whose receipt was sent on 3_2 still says so`() = test {
        keepReceipts()
        reader.server = { state(emptyList(), receipts = RECEIPTS) }
        receivedOn32()
        // One Paykit sent from here is still on its way, while 3.2 already sent one for the same payment.
        sentReceipts.add("message", listOf(LIGHTNING))

        assertTrue(sut.run(list))

        val sent = PaykitReceiptStatus.SENT
        val statuses = mapOf(LIGHTNING to sent, ONCHAIN to sent, "0xreceived:1" to sent)
        assertEquals(statuses, sentReceipts.statuses.first())

        val before = sentReceipts.sent()
        openToken.value = 2
        assertTrue(sut.run(list))
        assertEquals(2, reader.fetches.size)
        assertEquals(before, sentReceipts.sent())
        assertEquals(statuses, sentReceipts.statuses.first())
    }

    @Test
    fun `a receipt sent on 3_2 waits for its payment after the import is done, without the homeserver`() = test {
        keepReceipts()
        reader.server = { state(listOf(contact(SAVED, "Alex")), receipts = RECEIPTS) }
        val sent = PaykitReceiptStatus.SENT

        // Right after a restore the activity may not be readable yet, or hold a part.
        activityAnswers(Result.failure(AppError("database")))
        assertTrue(sut.run(list))
        sut.tellEndedPlans(sut.endedPlans.value!!) {}
        assertTrue(isDone())
        assertEquals(setOf(SAVED), list.contacts)
        assertEquals(mapOf("0xreceived:1" to sent), sentReceipts.statuses.first())

        reader.server = { unavailable() }
        isOnline.value = ConnectivityState.DISCONNECTED
        list.contacts = emptySet()
        received(lightning(LIGHTNING))
        restart()
        assertEquals(mapOf("0xreceived:1" to sent, LIGHTNING to sent), sentReceipts.statuses.first())

        received(lightning(LIGHTNING), onchain(ONCHAIN))
        restart()
        val all = listOf("0xreceived:1", LIGHTNING, ONCHAIN).associateWith { sent }
        assertEquals(all, sentReceipts.statuses.first())

        val reads = mockingDetails(activityRepo).invocations.size
        restart()
        assertEquals(reads, mockingDetails(activityRepo).invocations.size, "Nothing is left to look for")
        assertEquals(1, reader.fetches.size)
        assertEquals(emptySet(), list.contacts, "Whom the user deleted since doesn't come back")
    }

    @Test
    fun `a receipt sent on 3_2 has its whole day from the first look, also after an import cut short`() = test {
        keepReceipts()
        reader.server = { state(listOf(contact(SAVED, "Alex")), receipts = RECEIPTS) }
        list.beforeChange = { throw AppError("cut short") }
        assertFailsWith<AppError> { sut.run(list) }

        now += 24.hours
        list.beforeChange = {}
        reader.server = { unavailable() }
        received()
        restart()
        receivedOn32()
        restart()

        assertEquals(setOf(LIGHTNING, ONCHAIN, "0xreceived:1"), sentReceipts.statuses.first().keys)
    }

    @Test
    fun `receipts of 3_2 that another phone's backup brings meanwhile are kept`() = test {
        val identity = PubkyPublicKeyFormat.toBytes(ACCOUNT)!!
        suspend fun bring(id: String) {
            val receipts = """{"since":${now.toEpochMilliseconds()},"occasions":{"$id":"payer|request|"}}"""
            val backup = """{"legacyImport":{"${identity.toHex()}":{"receipts":$receipts}}}"""
            walletBackup.update { it + Json.decodeFromString<PaykitWalletBackup>(backup) }
        }
        fun left() = walletBackup.load().legacyReceipts(identity).keys
        var next = "during the look"
        keepReceipts()
        reader.server = {
            bring("during the read")
            state(emptyList(), receipts = RECEIPTS)
        }
        whenever { activityRepo.getActivities(txType = PaymentType.RECEIVED) }.doSuspendableAnswer {
            bring(next)
            Result.success(listOf(lightning(LIGHTNING)))
        }

        assertTrue(sut.run(list))
        val missing = RECEIPTS[2].receiptId
        assertEquals(setOf("during the read", "during the look", missing), left())

        sut.tellEndedPlans(sut.endedPlans.value!!) {}
        now += 24.hours
        next = "during the last look"
        restart()
        assertEquals(setOf("during the last look"), left())
    }

    @Test
    fun `a receipt sent on 3_2 waits a day for its payment, from the first look for it`() = test {
        keepReceipts()
        assertFails { sut.run(list) }

        // The import alone took a day.
        now += 24.hours
        reader.server = { state(emptyList(), receipts = RECEIPTS) }
        received()
        restart()

        now += 23.hours
        received(lightning(LIGHTNING))
        restart()

        // Also when the activity can't be read then.
        now += 1.hours
        activityAnswers(Result.failure(AppError("database")))
        restart()

        received(lightning(LIGHTNING), onchain(ONCHAIN))
        restart()
        val found = listOf("0xreceived:1", LIGHTNING).associateWith { PaykitReceiptStatus.SENT }
        assertEquals(found, sentReceipts.statuses.first())
        assertTrue(isDone())
    }

    @Test
    fun `a receipt sent on 3_2 comes from the backup's copy without the homeserver`() = test {
        keepReceipts()
        reader.export = { state(emptyList(), receipts = RECEIPTS) }
        reader.server = { unavailable() }
        receivedOn32()

        assertFalse(sut.run(list))

        val sent = listOf(LIGHTNING, ONCHAIN, "0xreceived:1").associateWith { PaykitReceiptStatus.SENT }
        assertEquals(sent, sentReceipts.statuses.first())
    }

    @Test
    fun `receipts sent on 3_2 that can't be decoded don't hold the import up`() = test {
        keep(export = false, sentReceipts = """{"$ACCOUNT":[{"id":1}]}""")
        reader.server = { state(emptyList(), receipts = RECEIPTS) }

        assertTrue(sut.run(list))

        assertEquals(emptyMap(), sentReceipts.statuses.first())
    }

    private suspend fun restart() {
        openToken.value += 1
        sut = createSut()
        assertTrue(sut.run(list))
        sut.endedPlans.value?.let { sut.tellEndedPlans(it) {} }
    }

    /** What 3.2 kept of [RECEIPTS]: all but one were sent, and that one only by another identity. */
    private fun keepReceipts() {
        val transfer = """{"identity":"$ACCOUNT","transferId":"0xReceived:1","requestId":{"counterparty":"$SAVED"}}"""
        val (ids, unsent) = RECEIPTS.map { it.receiptId }.let { it.dropLast(1) to it.takeLast(1) }
        keep(
            export = true,
            usdt = """{"receipts":[$transfer]}""",
            sentReceipts = Json.encodeToString(mapOf(ACCOUNT to ids, BLOCKED to unsent)),
        )
    }

    private fun receivedOn32() = received(lightning(LIGHTNING), onchain(ONCHAIN), lightning(UNSENT), lightning(PAYEES))

    private fun received(vararg activities: Activity) = activityAnswers(Result.success(activities.toList()))

    private fun activityAnswers(activities: Result<List<Activity>>) {
        whenever { activityRepo.getActivities(txType = PaymentType.RECEIVED) }.thenReturn(activities)
    }

    private fun lightning(id: String) = Activity.Lightning(
        LightningActivity.create(
            id = id,
            txType = PaymentType.RECEIVED,
            status = PaymentState.SUCCEEDED,
            value = 1uL,
            invoice = "",
            timestamp = 1uL,
        )
    )

    private fun onchain(id: String) = Activity.Onchain(
        OnchainActivity.create(
            id = "activity",
            txType = PaymentType.RECEIVED,
            txId = id,
            value = 1uL,
            fee = 0uL,
            address = "",
            timestamp = 1uL,
        )
    )
}
