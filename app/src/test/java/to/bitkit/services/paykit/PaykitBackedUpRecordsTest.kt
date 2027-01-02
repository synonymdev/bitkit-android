package to.bitkit.services.paykit

import com.synonym.bitkitcore.LegacyPaykitBackup
import com.synonym.paykit.MessageDelivery
import com.synonym.paykit.NativeWallet
import com.synonym.paykit.PayeeRequest
import com.synonym.paykit.PayeeStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import to.bitkit.data.backup.PaykitWalletBackupStore
import to.bitkit.data.keychain.Keychain
import to.bitkit.ext.fromHex
import to.bitkit.ext.toHex
import to.bitkit.models.PaykitAllowanceLimits
import to.bitkit.models.PaykitWalletBackup
import to.bitkit.models.PubkyPublicKeyFormat
import to.bitkit.repositories.WalletBackupSnapshotChanged
import to.bitkit.test.memoryKeychain
import java.io.File
import java.io.IOException
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** `resources/paykit-wallet-backup.json` is the same file in bitkit-ios, with entries of both apps and a later one. */
class PaykitBackedUpRecordsTest {
    private companion object {
        val IDENTITY = ByteArray(32) { 4 }
        val OTHER_IDENTITY = ByteArray(32) { 5 }
        val RECORD = ByteArray(32) { 6 }
        const val IOS_REQUEST = "0f8fad5b-d9cb-469f-a165-70867728950e"
        const val DOLLAR_REQUEST = "7c9e6679-7425-40de-944b-e07fc1f90ae7"
        const val RECEIPT = "eeeeffff-1111-4222-8333-000000000001"
    }

    @get:Rule
    val folder = TemporaryFolder()

    private val wallet = mock<NativeWallet>()
    private val keychain = memoryKeychain()
    private val saved = PaykitWalletBackupStore(keychain, Json)
    private val sample = Json.parseToJsonElement(
        requireNotNull(javaClass.getResourceAsStream("/paykit-wallet-backup.json")).bufferedReader().readText()
    ).jsonObject
    private lateinit var usdtContacts: PaykitUsdtContacts
    private lateinit var receipts: PaykitReceipts
    private lateinit var orders: PaykitJsonFile<List<PaykitSentRequest>>
    private lateinit var requests: PaykitWalletRequests
    private lateinit var sut: PaykitBackedUpRecords

    @Before
    fun setUp() {
        openStore()
        sut = PaykitBackedUpRecords(saved, { usdtContacts }, { receipts }, { requests }, keychain, Json)
    }

    private fun openStore() {
        fun file(name: String) = File(folder.root, name)
        usdtContacts = PaykitUsdtContacts(
            PaykitJsonFile(file("contacts.json"), PaykitUsdtContacts.serializer) { emptyMap() },
            identity = { KeychainPaykitEnrollmentStateStore(keychain, Json).load()?.identity },
            saved::onRecordsChanged,
        )
        receipts = PaykitReceipts(
            PaykitJsonFile(file("receipts.json"), ListSerializer(PaykitReceipt.serializer())) { emptyList() },
            saved::onRecordsChanged,
        )
        orders = PaykitJsonFile(file("sent.json"), ListSerializer(PaykitSentRequest.serializer())) { emptyList() }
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
            walletBackup = saved,
            plans = PaykitPaymentPlans(),
            effects = { null },
            usdtAddress = { "0xabc" },
            orderPayments = mock { onBlocking { find(any()) } doReturn emptyMap() },
            receipts = receipts,
            rails = { mock() },
            ioDispatcher = Dispatchers.Unconfined,
            onBackupChanged = saved::onRecordsChanged,
        )
    }

    private suspend fun enroll(identity: ByteArray) {
        val state = PaykitEnrollmentState(
            "ref",
            "key",
            "auth",
            appId = "app",
            PaykitEnrollmentState.SCOPES,
            identity = PubkyPublicKeyFormat.fromBytes(identity),
        )
        keychain.upsertString(Keychain.Key.PAYKIT_ENROLLMENT.name, Json.encodeToString(state))
    }

    private fun backup(vararg parts: Pair<String, JsonElement>) = PaykitWalletBackup(JsonObject(mapOf(*parts)))

    private fun json(backup: PaykitWalletBackup) = Json.encodeToJsonElement(backup).jsonObject

    private fun JsonObject.sent(identity: ByteArray = IDENTITY) =
        getValue("sentRequests").jsonObject.getValue(identity.toHex()).jsonObject

    private fun sampleOrders() = sample.sent().getValue(IOS_REQUEST).jsonObject.let { ios ->
        val dollar = sample.sent().getValue(DOLLAR_REQUEST).jsonObject
        fun JsonObject.text(name: String) = (getValue(name) as JsonPrimitive).content
        listOf(
            PaykitSentRequest(
                id = IOS_REQUEST,
                payer = ios.text("payer"),
                sats = 1500uL,
                note = "Coffee",
                createdAtMs = 1766361600123,
                expiresAtMs = 1766448000123,
                invoice = "lnbcrt15u1request",
                address = "bcrt1qrequest",
                requestHash = "22".repeat(32),
                status = PaykitSentRequest.Status.PAID,
                paidWith = PaykitMethodAttempt.Rail.LIGHTNING,
                paidAtMs = 1766365200000,
            ),
            PaykitSentRequest(
                id = DOLLAR_REQUEST,
                payer = dollar.text("payer"),
                sats = 5123uL,
                note = "",
                createdAtMs = 1766361700456,
                expiresAtMs = 1766448100456,
                address = "bcrt1qother",
                requestHash = "33".repeat(32),
                status = PaykitSentRequest.Status.PAID,
                usdCents = 500uL,
                usdtUnits = 5_000_000uL,
                usdtReceived = PaykitUsdtReceived(sample.transfer(), 5_000_000uL, 1766361900000),
                receiptMsgId = RECEIPT,
            ),
        )
    }

    // Its record in Paykit, with a payment proof.
    private fun proven(order: PaykitSentRequest) = PayeeRequest(
        record = RECORD,
        payer = OTHER_IDENTITY,
        requestHash = order.requestHash?.fromHex(),
        paymentReference = null,
        destination = null,
        amount = PaykitBitcoin.amount(order.sats),
        label = null,
        attemptId = order.attemptId,
        status = PayeeStatus.PROOF_RECEIVED,
        stopReason = null,
        stoppedBy = null,
        divergent = false,
        recurring = false,
        recurrence = null,
        perPeriodEndpoints = false,
        createdAtMs = null,
        acceptanceCreatedAtMs = null,
        proposalExpiresAtMs = null,
        paymentDeadlineMs = null,
        periodDeadlineS = null,
        acceptedEndpointIdentifiers = null,
        conversion = null,
        metadataJson = null,
        periods = emptyList(),
    )

    private fun JsonObject.contacts() = getValue("usdtContacts").jsonObject.mapValues { (_, contacts) ->
        contacts.jsonObject.mapValues { (it.value as JsonPrimitive).content }
    }

    private fun JsonObject.transfer() = contacts().getValue(IDENTITY.toHex()).keys.first()

    @Test
    fun `both apps' records come back and the next backup carries every part on`() = runTest {
        enroll(IDENTITY)
        saved.update { it + PaykitWalletBackup(sample) }
        assertEquals(setOf("77".repeat(32), "88".repeat(32)), saved.load().locksReaders(IDENTITY))

        sut.restore(wallet)

        assertEquals(sample.contacts(), usdtContacts.backup())
        assertEquals(setOf("11".repeat(32), sample.transfer()), receipts.sent().flatMap { it.payments }.toSet())
        assertEquals(sampleOrders(), orders.load())
        // A payment without a proof is this app's paid status; all else stays as written, also what it can't show.
        val expected = JsonObject(sample.sent().getValue(IOS_REQUEST).jsonObject + ("status" to JsonPrimitive("paid")))
        val snapshot = json(sut.snapshot())
        assertEquals(sample - "sentRequests" - "receipts", snapshot - "sentRequests" - "receipts")
        assertEquals(sample.sent() + (IOS_REQUEST to expected), snapshot.sent().toMap())
        assertEquals(sample.sent(OTHER_IDENTITY), snapshot.sent(OTHER_IDENTITY))
    }

    @Test
    fun `this phone's records are written as the other app reads them`() = runTest {
        enroll(IDENTITY)
        val dollar = sampleOrders().last()
        usdtContacts.set("transfer", "contact")
        val receipt = PaykitReceipt(listOf(sample.transfer()), RECEIPT, PaykitReceiptStatus.SENT)
        receipts.restore(listOf("HASH"), listOf(receipt))
        val unclear = dollar.copy(id = "unclear", requestHash = null, status = PaykitSentRequest.Status.SENDING)
        val subscription = dollar.copy(id = "subscription", frequency = SubscriptionFrequency.MONTHLY)
        orders.save(listOf(dollar, unclear, subscription))

        val snapshot = json(sut.snapshot())

        assertEquals(mapOf(IDENTITY.toHex() to mapOf("transfer" to "contact")), snapshot.contacts())
        assertEquals(Json.parseToJsonElement("""["${sample.transfer()}","hash"]"""), snapshot["receipts"])
        assertEquals(mapOf(DOLLAR_REQUEST to sample.sent()[DOLLAR_REQUEST]), snapshot.sent().toMap())
    }

    @Test
    fun `a receipt of unknown delivery is backed up with its request but not as sent`() = runTest {
        enroll(IDENTITY)
        orders.save(listOf(sampleOrders().last()))
        receipts.restore(
            emptyList(),
            listOf(PaykitReceipt(listOf(sample.transfer()), RECEIPT, PaykitReceiptStatus.UNKNOWN)),
        )

        val snapshot = json(sut.snapshot())

        val receipt = snapshot.sent().getValue(DOLLAR_REQUEST).jsonObject.getValue("receipt").jsonObject
        assertEquals(JsonPrimitive(true), receipt["deliveryUnknown"])
        assertEquals(emptyList(), snapshot["receipts"]?.jsonArray.orEmpty())
    }

    @Test
    fun `only a receipt the payer has is backed up with its request`() = runTest {
        enroll(IDENTITY)
        orders.save(listOf(sampleOrders().last()))
        fun receipt() = json(sut.snapshot()).sent().getValue(DOLLAR_REQUEST).jsonObject["receipt"]

        receipts.add(RECEIPT, listOf(sample.transfer()))
        assertNull(receipt(), "Paykit withdraws a receipt still on its way at a restore")

        whenever(wallet.messageDelivery(RECEIPT)).thenReturn(MessageDelivery.Accepted(1uL))
        receipts.refresh(wallet)
        assertEquals(sample.sent().getValue(DOLLAR_REQUEST).jsonObject.getValue("receipt"), receipt())
    }

    @Test
    fun `a restored request reads paid in usdt at once, also when Paykit has no record of it`() = runTest {
        enroll(IDENTITY)
        val receipted = proven(sampleOrders().last()).copy(status = PayeeStatus.RECEIPTED)
        for (activity in listOf(activityList(), activityList(receipted))) {
            whenever(wallet.payeeActivity()).thenReturn(activity)
            orders.save(emptyList())
            saved.update { PaykitWalletBackup(sample) }

            sut.restore(wallet)

            repeat(2) {
                val restored = orders.load().single { it.id == DOLLAR_REQUEST }
                assertEquals(500uL, restored.usdCents)
                assertEquals(PaykitSentRequest.UsdtResult.VERIFIED, restored.usdtResult)
                requests.followOrders(wallet)
            }
        }
        verify(wallet, never()).confirmPayment(any(), anyOrNull())
    }

    @Test
    fun `a request backed up without its receipt reads paid in usdt, and keeps it, once Paykit named it`() =
        runTest {
            enroll(IDENTITY)
            val whole = sample.sent().getValue(DOLLAR_REQUEST)
            val older = JsonObject(mapOf(DOLLAR_REQUEST to JsonObject(whole.jsonObject - "receipt")))
            saved.update {
                backup(
                    "sentRequests" to JsonObject(mapOf(IDENTITY.toHex() to older)),
                    "receipts" to sample.getValue("receipts"),
                )
            }
            sut.restore(wallet)
            val restored = orders.load().single()
            assertNull(restored.usdtResult)
            whenever(wallet.payeeActivity())
                .thenReturn(activityList(proven(restored).copy(status = PayeeStatus.RECEIPTED, attemptId = "attempt")))
            whenever(wallet.confirmPayment(RECORD, null)).thenAnswer {
                requests.onPaymentVerified("attempt", listOf(sample.transfer()), restored.usdtReceived)
                RECEIPT
            }

            requests.followOrders(wallet)
            receipts.refresh(wallet)

            assertEquals(PaykitSentRequest.UsdtResult.VERIFIED, orders.load().single().usdtResult)
            assertEquals(whole, json(sut.snapshot()).sent().getValue(DOLLAR_REQUEST))
        }

    // What two phones backed up of one request, field by field: what the first has stays.
    private fun merged(here: Map<String, JsonElement>, there: Map<String, JsonElement>) = listOf(here, there)
        .map { JsonObject(mapOf(IDENTITY.toHex() to JsonObject(mapOf(DOLLAR_REQUEST to JsonObject(it))))) }
        .map { backup("sentRequests" to it) }
        .reduce { all, next -> all + next }

    @Test
    fun `the receipt of another phone's backup makes a request paid, also one that isn't here yet`() = runTest {
        enroll(IDENTITY)
        val paid = sample.sent().getValue(DOLLAR_REQUEST).jsonObject
        val open = paid - "receipt" - "usdtReceived" + ("status" to JsonPrimitive("requested"))
        saved.update { merged(open, paid) }
        val receipted = sampleOrders().last().copy(status = PaykitSentRequest.Status.REQUESTED)
        for (here in listOf(emptyList(), listOf(receipted))) {
            orders.save(here)

            sut.restore(wallet)

            assertEquals(listOf(sampleOrders().last()), orders.load())
            assertEquals(PaykitSentRequest.UsdtResult.VERIFIED, orders.load().single().usdtResult)
        }
    }

    // The proof one phone knew named a transfer that didn't pay the request; the other phone knew what did.
    @Test
    fun `a request takes no usdt transfer that its receipt doesn't name`() = runTest {
        enroll(IDENTITY)
        val paid = sample.sent().getValue(DOLLAR_REQUEST).jsonObject
        val unpaid = paid - "receipt" + ("status" to JsonPrimitive("proofReceived"))
        val whole = sampleOrders().last()
        val open = whole.copy(
            status = PaykitSentRequest.Status.REQUESTED,
            receiptMsgId = null,
            usdtReceived = null,
        )
        val holder = open.copy(id = "holder", requestHash = "44".repeat(32), usdtReceived = whole.usdtReceived)
        val expected = whole.copy(receiptMsgId = "another", usdtReceived = null)
        for (payment in listOf("11".repeat(32), "0x${"8d".repeat(32)}:3")) {
            val receipt = Json.parseToJsonElement("""{"msgId":"another","payments":["$payment"]}""")
            saved.update { merged(unpaid, paid - "usdtReceived" + ("receipt" to receipt)) }
            for (here in listOf(emptyList(), listOf(open))) {
                orders.save(listOf(holder) + here)

                sut.restore(wallet)

                assertEquals(listOf(holder, expected), orders.load(), payment)
                assertNull(orders.load().last().usdtResult)
            }

            // Nor does it keep the transfer from the request it paid, which comes back later.
            orders.save(emptyList())
            sut.restore(wallet)
            val other = JsonObject(paid + ("requestHash" to JsonPrimitive(holder.requestHash)))
            val credited = JsonObject(mapOf(IDENTITY.toHex() to JsonObject(mapOf(holder.id to other))))
            saved.update { backup("sentRequests" to credited) }

            sut.restore(wallet)

            assertEquals(listOf(null, whole.usdtReceived), orders.load().map { it.usdtReceived }, payment)
            assertEquals(PaykitSentRequest.UsdtResult.VERIFIED, orders.load().last().usdtResult)
        }
    }

    @Test
    fun `a request that another phone knows is paid is paid here, also before its receipt is sent`() = runTest {
        enroll(IDENTITY)
        val paid = sample.sent().getValue(DOLLAR_REQUEST).jsonObject - "receipt"
        saved.update { merged(paid, paid) }
        val expected = sampleOrders().last().copy(receiptMsgId = null)
        orders.save(listOf(expected.copy(status = PaykitSentRequest.Status.REQUESTED, usdtReceived = null)))

        sut.restore(wallet)

        assertEquals(listOf(expected), orders.load())
    }

    @Test
    fun `a request is paid as the one of two backups that knows so says, whichever is first`() = runTest {
        enroll(IDENTITY)
        val receipted = sample.sent().getValue(DOLLAR_REQUEST).jsonObject
        val paid = receipted - "receipt"
        val underpaid = Json.parseToJsonElement("""{"transfer":"another","units":1,"receivedAt":1766361800000}""")
        val open = paid + ("status" to JsonPrimitive("proofReceived")) + ("usdtReceived" to underpaid)
        // As the iOS app writes one paid without a proof.
        val timed = open + mapOf(
            "status" to JsonPrimitive("accepted"),
            "paidAt" to JsonPrimitive(1766361900000),
            "paidWith" to JsonPrimitive("onchain"),
        )
        val verified = sampleOrders().last()
        assertEquals(PaykitSentRequest.UsdtResult.VERIFIED, verified.usdtResult)
        val inUsdt = verified.copy(receiptMsgId = null)
        val inBitcoin = inUsdt.copy(
            paidAtMs = 1766361900000,
            paidWith = PaykitMethodAttempt.Rail.ONCHAIN,
            usdtReceived = PaykitUsdtReceived("another", 1uL, 1766361800000),
        )
        for ((copy, expected) in listOf(receipted to verified, paid to inUsdt, timed to inBitcoin)) {
            for (backup in listOf(merged(open, copy), merged(copy, open))) {
                orders.save(emptyList())
                saved.update { backup }

                sut.restore(wallet)

                assertEquals(listOf(expected), orders.load())
            }
        }
    }

    // A transfer that didn't pay the request can be known here, or beside a payment whose receipt isn't there yet.
    @Test
    fun `a request shows the usdt transfer that paid it, as the one that knows so says`() = runTest {
        enroll(IDENTITY)
        val receipted = sample.sent().getValue(DOLLAR_REQUEST).jsonObject
        val paid = receipted - "receipt"
        val underpaid = Json.parseToJsonElement("""{"transfer":"another","units":1,"receivedAt":1766361800000}""")
        val unclear = paid + ("usdtReceived" to underpaid)
        val verified = sampleOrders().last()
        val open = verified.copy(
            status = PaykitSentRequest.Status.PROOF_RECEIVED,
            receiptMsgId = null,
            usdtReceived = PaykitUsdtReceived("another", 1uL, 1766361800000),
        )
        orders.save(listOf(open))
        saved.update { merged(paid, paid) }
        sut.restore(wallet)
        assertEquals(listOf(verified.copy(receiptMsgId = null)), orders.load())

        for (backup in listOf(merged(unclear, receipted), merged(receipted, unclear))) {
            for (here in listOf(emptyList(), listOf(open), listOf(open.copy(status = verified.status)))) {
                orders.save(here)
                saved.update { backup }

                sut.restore(wallet)

                assertEquals(listOf(verified), orders.load())
                assertEquals(PaykitSentRequest.UsdtResult.VERIFIED, orders.load().single().usdtResult)
            }
        }
    }

    @Test
    fun `a request ended as the one of two backups that knows so says, unless it was paid`() = runTest {
        enroll(IDENTITY)
        val paid = sample.sent().getValue(DOLLAR_REQUEST).jsonObject - "receipt"
        val open = paid - "usdtReceived" + ("status" to JsonPrimitive("requested"))
        val sending = open + ("status" to JsonPrimitive("sending"))
        for (status in listOf(PaykitSentRequest.Status.FAILED, PaykitSentRequest.Status.CANCELLED)) {
            val ended = open + ("status" to JsonPrimitive(status.name.lowercase()))
            val others = listOf(open to status, sending to status, paid to PaykitSentRequest.Status.PAID)
            for ((other, expected) in others) {
                for (backup in listOf(merged(other, ended), merged(ended, other))) {
                    orders.save(emptyList())
                    saved.update { backup }

                    sut.restore(wallet)

                    assertEquals(listOf(expected), orders.load().map { it.status }, "$status")
                }
            }
        }
    }

    @Test
    fun `a request with its receipt takes the usdt transfer from a copy with the same one only`() = runTest {
        enroll(IDENTITY)
        val paid = sample.sent().getValue(DOLLAR_REQUEST).jsonObject
        saved.update { merged(paid, paid) }
        val whole = sampleOrders().last()
        orders.save(listOf(whole.copy(usdtReceived = null)))

        sut.restore(wallet)

        assertEquals(listOf(whole), orders.load())
        assertEquals(PaykitSentRequest.UsdtResult.VERIFIED, orders.load().single().usdtResult)

        val another = whole.copy(receiptMsgId = "another", usdtReceived = null)
        orders.save(listOf(another))
        sut.restore(wallet)
        assertEquals(listOf(another), orders.load())
    }

    @Test
    fun `what the user chose is written as in the sample, and read from it`() {
        val payee = "06".repeat(32)
        val (first, second) = listOf("2a", "2b").map { "$payee:${it.repeat(32)}" }
        val (set, asked) = listOf("77", "88").map { it.repeat(32) }
        val limits = PaykitAllowanceLimits(perPaymentUsd = 5, monthlyUsd = 50)

        val written = json(
            PaykitWalletBackup()
                .withAllowanceLimits(IDENTITY, set, limits)
                .withAllowancePresented(IDENTITY, asked)
                .withSubscriptionPresented(IDENTITY, first)
                .withDismissedPeriod(IDENTITY, first, startsAt = 1_767_225_600_000uL)
                .withDismissedPeriod(IDENTITY, first, startsAt = 1_769_904_000_250uL)
        )

        fun JsonObject.part(name: String) =
            (get(name) as? JsonObject)?.get(IDENTITY.toHex())?.jsonObject.orEmpty()
        assertEquals(sample.part("allowances").filterKeys { it in listOf(set, asked) }, written.part("allowances"))
        assertEquals(sample.part("subscriptions").filterKeys { it == first }, written.part("subscriptions"))
        val read = PaykitWalletBackup(sample)
        assertEquals(mapOf(set to limits), read.allowanceLimits(IDENTITY), "Limits of a later version aren't known")
        assertEquals(setOf(asked), read.presentedAllowances(IDENTITY))
        assertEquals(setOf(first, second), read.presentedSubscriptions(IDENTITY))
        val dismissed = mapOf(first to setOf(1_767_225_600_000uL, 1_769_904_000_250uL))
        assertEquals(dismissed, read.dismissedPeriods(IDENTITY))
        assertEquals(listOf(PaykitAllowanceLimits(20, 200)), read.allowanceLimits(OTHER_IDENTITY).values.toList())
        assertEquals(emptySet(), read.presentedSubscriptions(OTHER_IDENTITY))
    }

    @Test
    fun `a restore replaces nothing this phone has`() = runTest {
        enroll(IDENTITY)
        val here = sampleOrders().first().copy(note = "Here", status = PaykitSentRequest.Status.CANCELLED)
        orders.save(listOf(here))
        usdtContacts.set(sample.transfer(), "here")
        saved.update { PaykitWalletBackup(sample) }

        sut.restore(wallet)
        sut.restore(wallet)

        assertEquals("here", usdtContacts.backup().getValue(IDENTITY.toHex())[sample.transfer()])
        assertEquals(listOf(here, sampleOrders().last()), orders.load())
        assertEquals(JsonPrimitive("Here"), json(sut.snapshot()).sent().getValue(IOS_REQUEST).jsonObject["note"])
    }

    @Test
    fun `what a request was paid with comes back as both apps write it`() = runTest {
        enroll(IDENTITY)
        val paid = sampleOrders().first()
        val names = mapOf(
            PaykitMethodAttempt.Rail.LIGHTNING to "lightning",
            PaykitMethodAttempt.Rail.ONCHAIN to "onchain",
            PaykitMethodAttempt.Rail.USDT to "usdt",
        )
        for ((rail, name) in names) {
            orders.save(listOf(paid.copy(paidWith = rail)))

            val snapshot = sut.snapshot()

            val written = json(snapshot).sent().getValue(IOS_REQUEST).jsonObject
            assertEquals(JsonPrimitive(name), written["paidWith"])
            saved.update { snapshot }
            orders.save(emptyList())
            sut.restore(wallet)
            assertEquals(rail, orders.load().single().paidWith)
        }
    }

    @Test
    fun `a subscription this phone proposed stays out of the backup, which can't tell its periods`() = runTest {
        enroll(IDENTITY)
        val (request, other) = sampleOrders()
        orders.save(listOf(request, other.copy(frequency = SubscriptionFrequency.MONTHLY)))

        assertEquals(setOf(IOS_REQUEST), json(sut.snapshot()).sent().keys)
    }

    @Test
    fun `requests read while another identity takes the store over are not filed under it`() = runTest {
        enroll(IDENTITY)
        orders.save(sampleOrders())
        var isReplaced = false
        val replaced = mock<PaykitWalletRequests>()
        whenever(replaced.backup(any())).thenAnswer { call ->
            requests.backup(call.getArgument(0)).also {
                if (isReplaced) return@also
                isReplaced = true
                orders.save(emptyList())
                runBlocking { enroll(OTHER_IDENTITY) }
            }
        }
        val sut = PaykitBackedUpRecords(saved, { usdtContacts }, { receipts }, { replaced }, keychain, Json)

        assertFailsWith<WalletBackupSnapshotChanged>("The backup is made again") { sut.snapshot() }
        assertEquals(PaykitWalletBackup(), sut.snapshot())
    }

    @Test
    fun `missing and unreadable parts restore nothing`() = runTest {
        enroll(IDENTITY)
        listOf(
            backup(),
            backup("usdtContacts" to JsonPrimitive(1), "receipts" to JsonPrimitive(2)),
            backup("usdtContacts" to Json.parseToJsonElement("""{"transfer":"contact","${IDENTITY.toHex()}":{}}""")),
            backup("sentRequests" to JsonObject(emptyMap())),
        ).forEach {
            saved.update { _ -> it }
            sut.restore(wallet)

            assertEquals(emptyMap(), usdtContacts.backup())
            assertEquals(emptyList(), receipts.sent())
            assertEquals(emptyList(), orders.load())
        }
        saved.update { PaykitWalletBackup() }
        assertEquals(PaykitWalletBackup(), sut.snapshot())
    }

    @Test
    fun `another identity's requests stay in the backup and are not shown`() = runTest {
        enroll(OTHER_IDENTITY)
        saved.update { PaykitWalletBackup(sample) }

        sut.restore(wallet)

        assertEquals(listOf("Another identity"), orders.load().map { it.note })
        assertEquals(sample.sent(), json(sut.snapshot()).sent())
    }

    @Test
    fun `whom an identity paid in USDT is never another one's and is there again once it is back`() = runTest {
        enroll(IDENTITY)
        usdtContacts.set("1", "mine")
        sut.keep()
        folder.root.listFiles().orEmpty().forEach { it.delete() }
        openStore()
        enroll(OTHER_IDENTITY)
        sut.restore(wallet)
        usdtContacts.set("2", "theirs")

        assertEquals(mapOf("2" to "theirs"), shown(OTHER_IDENTITY))
        assertEquals(mapOf("1" to "mine"), shown(IDENTITY))
        assertEquals(emptyMap(), usdtContacts.contacts(flowOf(null)).first(), "Nobody is signed in")
        val expected = mapOf(
            IDENTITY.toHex() to mapOf("1" to "mine"),
            OTHER_IDENTITY.toHex() to mapOf("2" to "theirs"),
        )
        assertEquals(expected, usdtContacts.backup())
        assertEquals(expected, json(sut.snapshot()).contacts())
    }

    private suspend fun shown(identity: ByteArray) =
        usdtContacts.contacts(flowOf(PubkyPublicKeyFormat.fromBytes(identity))).first()

    @Test
    fun `the records of a store that is deleted stay in the wallet backup`() = runTest {
        enroll(IDENTITY)
        orders.save(sampleOrders())
        receipts.restore(
            emptyList(),
            listOf(PaykitReceipt(listOf(sample.transfer()), RECEIPT, PaykitReceiptStatus.SENT)),
        )
        usdtContacts.set("transfer", "contact")
        val before = sut.snapshot()

        sut.keep()
        folder.root.listFiles().orEmpty().forEach { it.delete() }
        openStore()
        enroll(OTHER_IDENTITY)

        assertEquals(before, sut.snapshot())
        enroll(IDENTITY)
        sut.restore(wallet)
        assertEquals(sampleOrders(), orders.load())
    }

    // As once a deleted profile's app left: its enrollment went before.
    @Test
    fun `what became of the records after the enrollment went is kept for whose they were`() = runTest {
        enroll(IDENTITY)
        val open = sampleOrders().last().copy(status = PaykitSentRequest.Status.REQUESTED)
        orders.save(listOf(open))
        sut.keep()
        keychain.delete(Keychain.Key.PAYKIT_ENROLLMENT.name)
        orders.save(listOf(open.copy(status = PaykitSentRequest.Status.CANCELLED)))

        sut.keep()
        assertEquals(PaykitBackedUpRequest.Status.REQUESTED, keptStatus(open.id))

        sut.keep(IDENTITY)
        assertEquals(PaykitBackedUpRequest.Status.CANCELLED, keptStatus(open.id))
    }

    private fun keptStatus(id: String) =
        Json.decodeFromJsonElement<PaykitBackedUpRequest>(saved.load().sentRequests(IDENTITY).getValue(id)).status

    @Test
    fun `another phone's backup is kept only for what this phone lacks`() = runTest {
        enroll(IDENTITY)
        saved.update { PaykitWalletBackup(sample) }
        sut.restore(wallet)
        val version = saved.backupStateVersion.value

        sut.add(PaykitWalletBackup(sample))
        assertEquals(version, saved.backupStateVersion.value, "Nothing is new, so no backup is asked for")

        sut.add(backup("receipts" to Json.parseToJsonElement("""["there"]""")))
        assertEquals(version + 1, saved.backupStateVersion.value)
        assertEquals(listOf("there"), sut.snapshot().receipts.filter { it == "there" })
    }

    @Test
    fun `a merge counts for the wallet's next open only when it brought a later signer ID`() = runTest {
        saved.update { it.withSignerId(IDENTITY, byteArrayOf(1), nowMs = 5) }

        sut.add(backup("receipts" to Json.parseToJsonElement("""["there"]""")))
        sut.add(PaykitWalletBackup().withSignerId(IDENTITY, byteArrayOf(2), nowMs = 4))
        assertEquals(0, sut.signerIdMerges.value)

        sut.add(PaykitWalletBackup().withSignerId(IDENTITY, byteArrayOf(2), nowMs = 6))
        assertEquals(1, sut.signerIdMerges.value)
        assertContentEquals(byteArrayOf(2), sut.snapshot().signerId(IDENTITY))
    }

    @Test
    fun `each change of a backed up record asks for a backup, and no other change does`() = runTest {
        enroll(IDENTITY)
        fun version() = saved.backupStateVersion.value
        usdtContacts.set("transfer", "contact")
        usdtContacts.set("transfer", "contact")
        assertEquals(1, version())

        receipts.add("msg", listOf("hash"))
        assertEquals(1, version(), "Paykit withdraws a receipt still on its way at a restore")
        whenever(wallet.messageDelivery("msg")).thenReturn(MessageDelivery.Accepted(1uL))
        receipts.refresh(wallet)
        assertEquals(2, version())

        val order = sampleOrders().last().copy(
            status = PaykitSentRequest.Status.PROOF_RECEIVED,
            attemptId = "attempt",
            usdtReceived = null,
            receiptMsgId = null,
        )
        requests.restore(listOf(order), wallet)
        requests.restore(listOf(order), wallet)
        assertEquals(3, version())
        whenever(wallet.payeeActivity()).thenReturn(activityList(proven(order)))
        whenever(wallet.confirmPayment(RECORD, null)).thenAnswer {
            requests.onUsdtReceived("attempt", PaykitUsdtReceived("transfer", 5uL, 6))
            null
        }
        requests.followOrders(wallet)
        assertEquals(4, version())
        val sending = order.copy(id = "sending", requestHash = null, status = PaykitSentRequest.Status.SENDING)
        requests.restore(listOf(sending), wallet)
        assertEquals(4, version(), "A request whose send may have failed isn't backed up")
    }

    @Test
    fun `a file that can't be read now fails the backup instead of leaving it empty`() = runTest {
        enroll(IDENTITY)
        for (name in listOf("contacts.json", "receipts.json", "sent.json")) {
            // A folder in its place is there and can't be read.
            val file = File(folder.root, name).apply { mkdir() }

            assertFailsWith<IOException>(name) { sut.snapshot() }
            assertFailsWith<IOException>(name) { sut.keep() }
            file.delete()
        }
        assertEquals(PaykitWalletBackup(), saved.load())
    }

    @Test
    fun `a damaged file leaves out its own part alone and the saved copy still goes in`() = runTest {
        enroll(IDENTITY)
        val order = sampleOrders().last()
        val files = mapOf(
            "contacts.json" to "usdtContacts",
            "receipts.json" to "receipts",
            "sent.json" to "sentRequests",
        )
        for ((name, part) in files) {
            openStore()
            folder.root.listFiles().orEmpty().forEach { it.delete() }
            saved.update { PaykitWalletBackup() }
            usdtContacts.set("transfer", "contact")
            receipts.restore(listOf("hash"))
            orders.save(listOf(order))
            val whole = json(sut.snapshot())
            File(folder.root, name).writeText("not json")

            assertEquals(whole - part, json(sut.snapshot()).toMap(), name)
            saved.update { PaykitWalletBackup(sample) }
            assertEquals(sample[part], json(sut.snapshot())[part], name)
            saved.update { PaykitWalletBackup() }
            sut.keep()
            assertEquals(whole - part, json(saved.load()).toMap(), name)
        }
    }

    @Test
    fun `a damaged file keeps only its own part from being restored`() = runTest {
        enroll(IDENTITY)
        saved.update { PaykitWalletBackup(sample) }
        val contacts = File(folder.root, "contacts.json").apply { writeText("not json") }

        sut.restore(wallet)

        assertEquals(setOf("11".repeat(32), sample.transfer()), receipts.sent().flatMap { it.payments }.toSet())
        assertEquals(sampleOrders(), orders.load())
        contacts.delete()
        File(folder.root, "receipts.json").writeText("not json")
        orders.save(emptyList())

        sut.restore(wallet)

        assertEquals(sample.contacts(), usdtContacts.backup())
        assertEquals(sampleOrders(), orders.load())
    }

    @Test
    fun `what the import from 3_2 keeps is written as in the sample, and read from it`() {
        val (alice, nameless) = listOf("yadycbog", "yhdoqba8").map { "pubky" + it.repeat(7).take(52) }
        fun payment(contact: String, value: String, asset: String, at: Long, kind: LegacyPaykitPayment.Kind) =
            LegacyPaykitPayment(contact, value, asset, at, kind)
        // A period paid by hand, as bitkit-core reads it from its proof.
        val byHand = legacyAttempt(
            id = "bbbbcccc-1111-4222-8333-000000000072",
            counterparty = alice,
            request = "aaaabbbb-1111-4222-8333-000000000007",
            period = "2026-03-01T00:00:00Z" to "2026-04-01T00:00:00Z",
            amount = "0.0002",
            asset = "btc",
            at = "2026-03-03T09:30:00Z",
            note = "Gym",
        )
        val payments = LegacyPaykitBackup(emptyList(), emptyList(), listOf(byHand), emptyList()).payments() + mapOf(
            "ccccdddd-1111-4222-8333-000000000001" to
                payment(alice, "12.34", "usd", 1_782_133_200_000, LegacyPaykitPayment.Kind.PAID)
                    .copy(note = "Coffee club", isAutoPaid = true),
            "ccccdddd-1111-4222-8333-000000000002" to
                payment(nameless, "0.00015", "btc", 1_782_203_400_250, LegacyPaykitPayment.Kind.PENDING),
            "ccccdddd-1111-4222-8333-000000000004" to
                payment(nameless, "0.0002", "btc", 1_782_203_300_000, LegacyPaykitPayment.Kind.FAILED),
            "ddddaabb-1111-4222-8333-000000000003" to
                payment(alice, "5", "usdt", 1_782_324_309_000, LegacyPaykitPayment.Kind.RECEIVED)
                    .copy(note = "Concert tickets"),
        )
        val (receipt, period) = listOf("6f54dde8-aa4d-4f14-8f52-4bf3f0f19b67", "ddddaabb-1111-4222-8333-000000000005")
        val receipts = listOf(
            legacyReceipt(receipt, alice, "4f1c2a3b-1d2e-4f5a-8b6c-7d8e9f0a1b2c"),
            legacyReceipt(period, nameless, "aaaabbbb-1111-4222-8333-000000000005", "2026-06-22T12:00:00Z" to ""),
        ).associate { it.receiptId to it.occasionKey }

        val written = PaykitWalletBackup()
            .withLegacyNames(IDENTITY, mapOf(alice to "Alice", nameless to ""), blocked = emptySet())
            .withLegacyRows(IDENTITY, payments.mapValues { Json.encodeToJsonElement(it.value) })
            .withLegacyReceipts(IDENTITY, receipts)
            .withLegacyReceiptsLookedFor(IDENTITY, emptySet(), nowMs = 1_782_324_309_000)
            .withLegacyNoticeShown(IDENTITY)
            .withLegacyImportDone(IDENTITY)

        val expected = sample.getValue("legacyImport").jsonObject.getValue(IDENTITY.toHex())
        assertEquals(expected, json(written).getValue("legacyImport").jsonObject.getValue(IDENTITY.toHex()))
        val read = PaykitWalletBackup(sample)
        val rows = read.legacyRows(IDENTITY).mapValues { Json.decodeFromJsonElement<LegacyPaykitPayment>(it.value) }
        assertEquals(payments, rows)
        assertEquals(receipts, read.legacyReceipts(IDENTITY))
        assertEquals(1_782_324_309_000, read.legacyReceiptsSince(IDENTITY))
        assertTrue(read.isLegacyNoticeShown(IDENTITY))
        assertTrue(read.legacyRows(OTHER_IDENTITY).isEmpty())
        assertFalse(read.isLegacyNoticeShown(OTHER_IDENTITY))
    }
}
