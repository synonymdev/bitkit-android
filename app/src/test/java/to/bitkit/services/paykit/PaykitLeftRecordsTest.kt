package to.bitkit.services.paykit

import com.synonym.paykit.NativeWallet
import com.synonym.paykit.RequestId
import dagger.Lazy
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.mockito.kotlin.any
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import to.bitkit.data.backup.PaykitWalletBackupStore
import to.bitkit.ext.toHex
import to.bitkit.models.PubkyPublicKeyFormat
import to.bitkit.test.memoryKeychain
import to.bitkit.utils.AppError
import java.io.File
import java.io.IOException
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class PaykitLeftRecordsTest {
    private companion object {
        val ALICE_BYTES = ByteArray(32) { 1 }
        val BOB_BYTES = ByteArray(32) { 2 }
        val PAYEE = ByteArray(32) { 4 }
        val ALICE = checkNotNull(PubkyPublicKeyFormat.fromBytes(ALICE_BYTES))
        val BOB = checkNotNull(PubkyPublicKeyFormat.fromBytes(BOB_BYTES))
        val SENDING = PaykitSentRequest.Status.SENDING
        val REQUESTED = PaykitSentRequest.Status.REQUESTED
        val CANCELLED = PaykitSentRequest.Status.CANCELLED
    }

    @get:Rule
    val folder = TemporaryFolder()

    private val keychain = memoryKeychain()
    private val walletBackup = PaykitWalletBackupStore(keychain, Json)
    private val automaticPayments = mock<PaykitAutomaticPayments>()

    // As in the service: null until an open wallet shows.
    private var wallet: NativeWallet? = null
    private var canWrite = true
    private lateinit var orders: PaykitJsonFile<List<PaykitSentRequest>>
    private lateinit var checks: PaykitPaymentChecks
    private lateinit var requests: PaykitWalletRequests
    private lateinit var records: PaykitBackedUpRecords
    private lateinit var sut: PaykitLeftRecords

    @Before
    fun setUp() = openStore()

    private val storeDirectory get() = File(folder.root, "store")
    private val leftFile get() = File(folder.root, "left/${PaykitLeftRecords.FILE}")

    /** Everything as after the app started again, on the files that are there. */
    private fun openStore() {
        fun file(name: String) = File(storeDirectory, name)
        orders = PaykitJsonFile(file("sent.json"), ListSerializer(PaykitSentRequest.serializer())) { emptyList() }
        checks = PaykitPaymentChecks(
            PaykitJsonFile(file("checks.json"), ListSerializer(PaykitPaymentCheck.serializer())) { emptyList() },
        )
        val receipts = PaykitReceipts(
            PaykitJsonFile(file("receipts.json"), ListSerializer(PaykitReceipt.serializer())) { emptyList() },
        )
        val effects = PaykitAppOutcomeEffects(checks, linkContact = { _, _ -> }, notify = { _, _ -> })
        requests = PaykitWalletRequests(
            wallet = { wallet },
            orders = orders,
            journal = PaykitMethodJournal(
                PaykitJsonFile(file("journal.json"), ListSerializer(PaykitMethodAttempt.serializer())) { emptyList() },
            ),
            ledger = PaykitJsonFile(
                file("outcomes.json"),
                MapSerializer(String.serializer(), PaykitOutcomeRank.serializer()),
            ) { emptyMap() },
            walletBackup = walletBackup,
            plans = PaykitPaymentPlans(),
            effects = { effects },
            usdtAddress = { "0xabc" },
            orderPayments = mock { onBlocking { find(any()) } doReturn emptyMap() },
            receipts = receipts,
            rails = { mock() },
            ioDispatcher = Dispatchers.Unconfined,
            isOpen = { canWrite && it === wallet },
        )
        val usdtContacts = PaykitUsdtContacts(
            PaykitJsonFile(file("contacts.json"), PaykitUsdtContacts.serializer) { emptyMap() },
            identity = { marker()?.identity },
        )
        records = PaykitBackedUpRecords(walletBackup, { usdtContacts }, { receipts }, { requests }, keychain, Json)
        sut = PaykitLeftRecords(
            file = PaykitJsonFile(leftFile, PaykitLeftRecords.serializer) { emptyMap() },
            requests = { requests },
            checks = checks,
            effects = Lazy { effects },
            automaticPayments = Lazy { automaticPayments },
        )
    }

    private fun marker(): PaykitEnrollmentState? = KeychainPaykitEnrollmentStateStore(keychain, Json).load()

    private suspend fun enroll(marker: PaykitEnrollmentState) =
        KeychainPaykitEnrollmentStateStore(keychain, Json).save { marker }

    private fun app(identity: String, appId: String) =
        PaykitEnrollmentState("ref of $appId", "key", "auth", appId, PaykitEnrollmentState.SCOPES, identity)

    private fun request(id: String, status: PaykitSentRequest.Status = REQUESTED, appId: String? = "0102") =
        PaykitSentRequest(
            id = id,
            payer = "pubkypayer",
            sats = 1_000uL,
            note = "Note of $id",
            createdAtMs = 5,
            requestHash = "hash of $id".takeIf { status != SENDING },
            msgId = "message of $id",
            appId = appId,
            status = status,
        )

    private fun attempt(id: String, paysFor: String? = null) = PaykitMethodAttempt(
        attemptId = id,
        endpoint = PaykitBitcoin.LIGHTNING_BOLT11,
        payload = "lnbcrt1",
        amountValue = "0.00001",
        rail = PaykitMethodAttempt.Rail.LIGHTNING,
        createdAtMs = 1,
        paymentHash = "hash of $id",
        paysFor = paysFor,
    )

    /** What the service does as [next] signs in where the store is of [marker]. */
    private suspend fun switch(marker: PaykitEnrollmentState, next: PaykitEnrollmentState) {
        records.keep()
        sut.putAway(marker)
        enroll(next)
        sut.bringBack(next)
    }

    private fun statuses() = orders.load().associate { it.id to it.status }

    private fun backedUp(identity: ByteArray): Set<String> = records.snapshot().sentRequests(identity).keys

    @Test
    fun `an identity's requests are never another one's, and are there as they were once it is back`() = runTest {
        val alice = app(ALICE, "0102")
        val bob = app(BOB, "0304")
        val sent = listOf(
            request("sent").copy(receiptMsgId = "receipt", expiresAtMs = 9),
            request("waiting", SENDING),
            request("subscription", appId = null).copy(frequency = SubscriptionFrequency.MONTHLY),
        )
        enroll(alice)
        orders.save(sent)

        // Nothing waits for the wallet backup, which may not go out for long, as without a connection.
        switch(alice, bob)

        assertEquals(emptyList(), orders.load())
        assertEquals(emptySet(), backedUp(BOB_BYTES))
        assertEquals(setOf("sent"), backedUp(ALICE_BYTES))
        val own = request("bob's", appId = "0304")
        orders.save(listOf(own))
        openStore()
        assertEquals(setOf("bob's"), backedUp(BOB_BYTES))
        assertEquals(setOf("sent"), backedUp(ALICE_BYTES))

        switch(bob, alice)
        assertEquals(sent, orders.load())
        assertEquals(setOf("sent"), backedUp(ALICE_BYTES))
        switch(alice, bob)
        assertEquals(listOf(own), orders.load())
    }

    @Test
    fun `a switch the app's end cut short loses nothing and brings nothing back twice`() = runTest {
        val alice = app(ALICE, "0102")
        val bob = app(BOB, "0304")
        val sent = listOf(request("first"), request("second"))
        enroll(alice)
        orders.save(sent)

        // Ended before the requests left the store's files.
        canWrite = false
        assertFailsWith<AppError> { sut.putAway(alice) }
        canWrite = true
        assertEquals(sent, orders.load())
        openStore()
        // Another one was sent since, as nobody else signed in then.
        sut.bringBack(alice)
        orders.save(orders.load() + request("third"))
        assertEquals(listOf("first", "second", "third"), orders.load().map { it.id })

        // Ended before the marker named the next identity.
        sut.putAway(alice)
        assertEquals(emptyList(), orders.load())
        openStore()
        sut.putAway(alice)
        enroll(bob)
        sut.bringBack(bob)
        assertEquals(emptyList(), orders.load())

        switch(bob, alice)
        assertEquals(listOf("first", "second", "third"), orders.load().map { it.id })
        sut.bringBack(alice)
        assertEquals(3, orders.load().size)
    }

    @Test
    fun `requests that can't be put away stay, and the switch fails`() = runTest {
        val alice = app(ALICE, "0102")
        enroll(alice)
        orders.save(listOf(request("sent")))
        // The folder can't be made where a file is.
        File(folder.root, "left").writeText("")

        assertFailsWith<Exception> { sut.putAway(alice) }

        assertEquals(setOf("sent"), statuses().keys)
    }

    @Test
    fun `what an app sent ends as another one takes its place, as far as nobody can pay it any more`() = runTest {
        val installed = app(ALICE, "0102")
        val cases = listOf(
            // It may still be listed, so what it sent can be paid. What it hadn't sent went with its store.
            installed to mapOf("sent" to REQUESTED, "waiting" to CANCELLED, "subscription" to CANCELLED),
            installed.removed() to mapOf("sent" to CANCELLED, "waiting" to CANCELLED, "subscription" to CANCELLED),
            // Ring ended its sign-in, and the identity may still list it.
            installed.revoked() to mapOf("sent" to REQUESTED, "waiting" to CANCELLED, "subscription" to CANCELLED),
            // Given up with a store that couldn't be opened, and not removed from the identity.
            installed.removed().replaced() to
                mapOf("sent" to REQUESTED, "waiting" to CANCELLED, "subscription" to CANCELLED),
        )
        for ((left, expected) in cases) {
            val subscription = request("subscription", SENDING, appId = null)
                .copy(frequency = SubscriptionFrequency.MONTHLY)
            orders.save(listOf(request("sent"), request("waiting", SENDING), subscription))
            sut.putAway(left)

            sut.bringBack(app(ALICE, "0506"))

            assertEquals(expected, statuses())
        }
        // The same app again, as from the backup of its store, sends what waits.
        orders.save(listOf(request("sent"), request("waiting", SENDING)))
        sut.putAway(installed)
        sut.bringBack(installed)
        assertEquals(mapOf("sent" to REQUESTED, "waiting" to SENDING), statuses())
    }

    @Test
    fun `a payment that may have gone out needs its check again though the store went with the next profile`() =
        runTest {
            val alice = app(ALICE, "0102").removed()
            val bob = app(BOB, "0304")
            val id = RequestId(PAYEE, ByteArray(32) { 9 })
            val key = PaykitIncomingRequest.key(id)
            enroll(alice)
            listOf(
                attempt("request", key),
                attempt("contact"),
                attempt("told"),
                attempt("failed", key).copy(state = PaykitMethodAttempt.State.FAILED),
                attempt("paid").copy(state = PaykitMethodAttempt.State.PAID),
            ).forEach(requests.journal::begin)
            // Paykit told of it before, and it never got an answer.
            val told = PaykitPaymentCheck("told", activityId = "hash of told")
            checks.save(told)
            switch(alice, bob)

            // Bob's profile is deleted, and the store with it.
            storeDirectory.deleteRecursively()
            openStore()
            assertEquals(emptyList(), checks.all())
            val again = app(ALICE, "0506")
            enroll(again)
            sut.bringBack(again)

            val expected = listOf(
                told,
                PaykitPaymentCheck("request", id.requestHash.toHex(), "hash of request"),
                PaykitPaymentCheck("contact", activityId = "hash of contact"),
            )
            assertEquals(expected.toSet(), checks.all().toSet())
            // Nor does an Allowance pay it a second time.
            verify(automaticPayments).keepForUser(eq(key), any())
        }

    @Test
    fun `a new app never hears how a payment of the one before ended, also where the store stayed`() = runTest {
        val alice = app(ALICE, "0102").removed()
        val id = RequestId(PAYEE, ByteArray(32) { 9 })
        val key = PaykitIncomingRequest.key(id)
        enroll(alice)
        listOf(attempt("request", key), attempt("contact"), attempt("failed")).forEach(requests.journal::begin)
        switch(alice, app(BOB, "0304"))
        requests.journal.update("failed") { it.copy(state = PaykitMethodAttempt.State.FAILED) }

        switch(app(BOB, "0304").removed(), app(ALICE, "0506"))

        val expected = listOf(
            PaykitPaymentCheck("request", id.requestHash.toHex(), "hash of request"),
            PaykitPaymentCheck("contact", activityId = "hash of contact"),
        )
        assertEquals(expected.toSet(), checks.all().toSet())
        verify(automaticPayments).keepForUser(eq(key), any())
    }

    @Test
    fun `what can't be kept for the user stays put away until it can`() = runTest {
        val alice = app(ALICE, "0102")
        enroll(alice)
        orders.save(listOf(request("sent")))
        for ((id, seed) in listOf("first" to 8, "second" to 9)) {
            val key = PaykitIncomingRequest.key(RequestId(PAYEE, ByteArray(32) { seed.toByte() }))
            requests.journal.begin(attempt(id, key))
        }
        switch(alice, app(BOB, "0304"))
        storeDirectory.deleteRecursively()
        openStore()
        var write: () -> Unit = { throw IOException() }
        doAnswer { write() }.whenever(automaticPayments).keepForUser(any(), any())

        assertFailsWith<IOException> { sut.bringBack(app(ALICE, "0506")) }
        assertEquals(listOf("first", "second"), checks.all().map { it.attemptId }, "Every warning comes first")

        checks.clear("first")
        write = {}
        sut.bringBack(app(ALICE, "0506"))
        assertEquals(listOf("first", "second"), checks.all().map { it.attemptId })
        assertEquals(setOf("sent"), statuses().keys)

        checks.clear("first")
        sut.bringBack(app(ALICE, "0506"))
        assertEquals(listOf("second"), checks.all().map { it.attemptId })
    }

    @Test
    fun `payments whose store stayed are told by it, and only their own identity gets them back`() = runTest {
        val alice = app(ALICE, "0102")
        val bob = app(BOB, "0304")
        val key = PaykitIncomingRequest.key(RequestId(PAYEE, ByteArray(32) { 9 }))
        enroll(alice)
        listOf(attempt("alice's", key), attempt("settled")).forEach(requests.journal::begin)
        switch(alice, bob)
        requests.journal.begin(attempt("bob's"))
        requests.journal.update("settled") { it.copy(state = PaykitMethodAttempt.State.FAILED) }

        switch(bob, alice)

        assertEquals(emptyList(), checks.all())
        verify(automaticPayments, never()).keepForUser(any(), any())
        storeDirectory.deleteRecursively()
        openStore()
        sut.bringBack(bob)
        assertEquals(listOf("bob's"), checks.all().map { it.attemptId })
    }

    @Test
    fun `a file that can't be read counts as nothing left, and never keeps an identity out`() = runTest {
        val alice = app(ALICE, "0102")
        enroll(alice)
        orders.save(listOf(request("sent")))
        leftFile.apply { parentFile?.mkdirs() }.writeText("damaged")

        sut.putAway(alice)
        assertEquals(emptyList(), orders.load())
        sut.bringBack(alice)
        assertEquals(setOf("sent"), statuses().keys)

        for (name in listOf("sent.json", "journal.json", "outcomes.json", "checks.json")) {
            File(storeDirectory, name).writeText("damaged")
            sut.putAway(alice)
        }
        assertEquals(emptyList(), orders.load(), "The next identity goes on with that file")
    }
}
